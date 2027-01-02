// 【模块职责】回归验证 Phase C1：多频道聊天与喇叭、PartySystem 17 op 与组队副本同步、城镇 AOI/移动广播。
// 【上游入口与下游输出】使用临时 SQLite 库与 4 个 EmbeddedChannel 模拟多人会话；不接触真实存档。
// 【线程模型与不变量】主线程同步推进 EmbeddedChannel 任务与断言；结束时清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增协议用例须核对真实 wire 编解码回读，不得跳过 17/17 覆盖断言。

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.admin.AdminSupport;
import org.jfzr.admin.ServerTuning;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.ConsumableUseDao;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.economy.ChatSync;
import org.jfzr.economy.ChatSync.Channel;
import org.jfzr.economy.ChatSync.ChatRequest;
import org.jfzr.economy.ChatSync.Status;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.handler.GameHandler;
import org.jfzr.game.GameContext;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.net.aoi.VillagePositionStream.ActionSync;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberProfile;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageReferences;

public final class PhaseCMultiplayerRegression {
  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static Session makeSession(
      SessionManager sm, int charId, String name, String stage, String sector, float x, float z) {
    var ch = new EmbeddedChannel();
    var s = new Session("s-" + charId, ch, Stage.GAME);
    s.account(name);
    s.characterId(charId);
    s.playerSerial(100 + charId);
    s.villageEntry(true);
    s.currentStage(stage);
    s.combatSector(sector);
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(new RoleBusinessFrames.Scene(100 + charId, 1, 1, "town", x, 0f, z, 0f, 0f, 1f, 1f,
        1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  private static void initDb(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE, password_hash TEXT, publisher TEXT, banned INTEGER DEFAULT 0, cash_point INTEGER DEFAULT 0)");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, slot_index INTEGER, name TEXT, class_id INTEGER, level INTEGER, exp INTEGER, gold INTEGER, dia INTEGER,"
          + "part_head INTEGER, part_upper INTEGER, part_lower INTEGER, part_hand INTEGER, part_foot INTEGER, part_face INTEGER, part_eye INTEGER,"
          + "color_head INTEGER, color_upper INTEGER, color_lower INTEGER, color_hand INTEGER, color_foot INTEGER, color_face INTEGER, color_eye INTEGER, delete_at TEXT)");
      st.execute("CREATE TABLE guild_member(guild_id INTEGER, character_id INTEGER)");
      for (int i = 1; i <= 4; i++) {
        String name = List.of("Alice", "Bob", "Carol", "Dave").get(i - 1);
        st.executeUpdate("INSERT INTO account(id,login,password_hash,publisher) VALUES(" + i + ",'" + name + "','h','t')");
        st.executeUpdate("INSERT INTO game_character VALUES(" + i + "," + i + ",0,'" + name + "',1,20,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,NULL)");
      }
      st.executeUpdate("INSERT INTO guild_member VALUES(99,1),(99,3)");
      initMegaphoneFixtureTables(st);
    }
    InventoryItemBusiness.bind(db, new EquipmentDao(db, ""));
  }

  private static void initMegaphoneFixtureTables(Statement st) throws Exception {
    st.execute("CREATE TABLE inventory_tab_map(tab_value INTEGER, code TEXT, scope TEXT)");
    st.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    st.execute("CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER, updated_at TEXT)");
    st.execute("CREATE TABLE ItemInfo(row_id INTEGER, Id TEXT, InventoryTab TEXT, UsableInfo_UseEffect TEXT, Grade TEXT, EquipInfo_MaxDurability REAL, EquipInfo_EquipPart TEXT, ItemLevel TEXT, src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)");
    st.execute("CREATE TABLE item_detail(equip_id INTEGER, attack_power REAL)");
    st.execute("CREATE TABLE consumable_item_definition(item_id TEXT PRIMARY KEY, definition_xml TEXT)");
    st.execute("CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER, tab INTEGER, slot_index INTEGER, item_row_id INTEGER, item_id TEXT, stack_count INTEGER, option_choice TEXT, equipped INTEGER DEFAULT 0, grade TEXT DEFAULT 'NORMAL', durability REAL DEFAULT 0, enhance_level INTEGER DEFAULT 0, expire_time TEXT DEFAULT '')");
    st.execute("CREATE TABLE character_item_use_event(event_id TEXT, character_id INTEGER, item_id TEXT, inventory_id INTEGER, effect TEXT, result_detail TEXT)");
    st.execute("CREATE TABLE equipment_instance_status(instance_id INTEGER, kind TEXT, status_key TEXT, value REAL)");
    st.executeUpdate("INSERT INTO inventory_tab_map VALUES(1,'CONSUME_TAB','ROLE')");
    st.executeUpdate("INSERT INTO InventoryExtendLevelInfo VALUES(1,48,0,'GeneralInfo_CN.xml')");
    st.executeUpdate("INSERT INTO ItemInfo VALUES(101,'ITEM_MEGAPHONE_STD','CONSUME_TAB','USE_MEGAPHONE','NORMAL',0,'NONE','1','','','')");
    st.executeUpdate("INSERT INTO ItemInfo VALUES(102,'ITEM_GIFT_BOX','CONSUME_TAB','OPEN_ITEMPACKAGE','NORMAL',0,'NONE','1','','','')");
    st.executeUpdate("INSERT INTO consumable_item_definition VALUES('ITEM_MEGAPHONE_STD','<item><UsableInfo><UseEffect value=\"USE_MEGAPHONE\"/><CanUseInVillage value=\"true\"/><CooldownCategory value=\"NONE\"/></UsableInfo></item>')");
    st.executeUpdate("INSERT INTO consumable_item_definition VALUES('ITEM_GIFT_BOX','<item><UsableInfo><UseEffect value=\"OPEN_ITEMPACKAGE\"/><CanUseInVillage value=\"true\"/><CooldownCategory value=\"NONE\"/></UsableInfo></item>')");
    // Bob (charId=2): 3 megaphones in tab 1 slot 0
    st.executeUpdate("INSERT INTO character_inventory(id,character_id,tab,slot_index,item_row_id,item_id,stack_count,option_choice,equipped) VALUES(1001,2,1,0,101,'ITEM_MEGAPHONE_STD',3,'',0)");
    // Dave (charId=4): 2 megaphones in slot 0, 2 non-megaphone gift boxes in slot 1 (slot 5 empty)
    st.executeUpdate("INSERT INTO character_inventory(id,character_id,tab,slot_index,item_row_id,item_id,stack_count,option_choice,equipped) VALUES(1002,4,1,0,101,'ITEM_MEGAPHONE_STD',2,'',0)");
    st.executeUpdate("INSERT INTO character_inventory(id,character_id,tab,slot_index,item_row_id,item_id,stack_count,option_choice,equipped) VALUES(1003,4,1,1,102,'ITEM_GIFT_BOX',2,'',0)");
  }

  private static int queryStackCount(Database db, long invId) {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT stack_count FROM character_inventory WHERE id=?")) {
      ps.setLong(1, invId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    } catch (Exception ex) {
      throw new AssertionError("queryStackCount failed", ex);
    }
  }

  private static void drain(Session... sessions) {
    for (Session s : sessions) {
      ((EmbeddedChannel) s.channel()).runPendingTasks();
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 1 && "--party-only".equals(args[0])) {
      testParty17OpcodesAndDungeonSync();
      testPartyWireEncodingAndRealCharacterSnapshots();
      System.out.println("PASS 17 owned party operations, dungeon sync, leader notice and directory pages");
      return;
    }
    Path tmpDir = Files.createTempDirectory("jfzr-phase-c1-");
    Path dbPath = tmpDir.resolve("test.db");
    try (Database db = new Database(dbPath.toString())) {
      initDb(db);
      testChatChannelsAndGuards(db);
      testChatDesignTypeAndUnicodeProfanity(db);

      testWhisperBlocklist(db);
      testAccountBlocklistAllChannelsAndEdgeCases(tmpDir);
      testChatAccountRateLimitAndLruAntiDos(db, tmpDir);
      testAccountMuteEnforcement(db);
      testParty17OpcodesAndDungeonSync();
      testPartyWireEncodingAndRealCharacterSnapshots();
      testAoiDefaultsAndMovementBroadcast();
      System.out.println("PASS: PhaseCMultiplayerRegression (chat + megaphone + rate-limit + audit + party 17-op + dungeon sync + AOI 0x66DC/0xA8B2/0x1379)");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tmpDir);
    }
  }

  private static void testChatChannelsAndGuards(Database db) {
    SessionManager sm = new SessionManager();
    Session alice = makeSession(sm, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sm, 2, "Bob", "TownA", "S1", 10f, 0f);
    Session carol = makeSession(sm, 3, "Carol", "TownB", "S1", 0f, 0f);
    Session dave = makeSession(sm, 4, "Dave", "TownB", "S1", 10f, 0f);
    ChatSync.setPartyResolver(id -> (id == 1 || id == 2) ? Set.of(1, 2) : Set.of());
    Map<Integer, List<String>> inbox = new HashMap<>();
    ChatSync.ChannelDelivery sink = (p, ch, sender, txt, d) ->
        inbox.computeIfAbsent(p.characterId(), k -> new ArrayList<>()).add(ch + ":" + sender + ":" + txt);

    var rGlobal = ChatSync.sendChat(db, sm, alice, new ChatRequest(Channel.GLOBAL, "",
        "hi <b>all</b> spamword", ""), sink);
    drain(alice, bob, carol, dave);
    check(rGlobal.status() == Status.OK && rGlobal.delivered() == 4, "global delivered=4");
    check(inbox.get(4).get(0).equals("GLOBAL:Alice:hi &lt;b&gt;all&lt;/b&gt; ***"), "escape+profanity");

    inbox.clear();
    var rVill = ChatSync.sendChat(db, sm, alice, new ChatRequest(Channel.VILLAGE, "", "town only", ""),
        sink);
    drain(alice, bob, carol, dave);
    check(rVill.delivered() == 2 && inbox.containsKey(1) && inbox.containsKey(2)
        && !inbox.containsKey(3), "village isolated");

    inbox.clear();
    var rParty = ChatSync.sendChat(db, sm, alice, new ChatRequest(Channel.PARTY, "", "party up", ""), sink);
    drain(alice, bob, carol, dave);
    check(rParty.delivered() == 2 && inbox.containsKey(1) && inbox.containsKey(2)
        && !inbox.containsKey(3), "party isolated");

    inbox.clear();
    var rGuild = ChatSync.sendChat(db, sm, alice, new ChatRequest(Channel.GUILD, "", "guild hi", ""), sink);
    drain(alice, bob, carol, dave);
    check(rGuild.delivered() == 2 && inbox.containsKey(1) && inbox.containsKey(3)
        && !inbox.containsKey(2), "guild isolated");

    inbox.clear();
    var rWhisper = ChatSync.sendChat(db, sm, alice, new ChatRequest(Channel.WHISPER, "Dave", "secret",
        ""), sink);
    drain(alice, bob, carol, dave);
    check(rWhisper.delivered() == 2 && inbox.containsKey(1) && inbox.containsKey(4)
        && !inbox.containsKey(2), "whisper target+echo");
    check(ChatSync.sendChat(db, sm, alice, new ChatRequest(Channel.WHISPER, "Ghost", "x", ""),
        sink).status() == Status.TARGET_OFFLINE, "offline whisper");

    testChatRateLimitAndMegaphone(db, sm, alice, bob, carol, dave, sink);
    var history = ChatSync.recentHistory(db, null, 20);
    check(history.size() >= 6, "chat_audit_log persisted >= 6 rows, got " + history.size());
  }

  private static void testWhisperBlocklist(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_friend_relation ("
              + "character_id INTEGER NOT NULL,"
              + "target_name TEXT NOT NULL,"
              + "relation_type TEXT NOT NULL,"
              + "memo TEXT NOT NULL DEFAULT '',"
              + "updated_at INTEGER NOT NULL,"
              + "PRIMARY KEY (character_id, target_name))");
      st.executeUpdate(
          "INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
              + "VALUES(2,'Alice','BLOCKED','',1)");
    }
    SessionManager sm = new SessionManager();
    Session alice = makeSession(sm, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sm, 2, "Bob", "TownA", "S1", 10f, 0f);
    Map<Integer, List<String>> inbox = new HashMap<>();
    ChatSync.ChannelDelivery sink = (p, ch, sender, txt, d) ->
        inbox.computeIfAbsent(p.characterId(), k -> new ArrayList<>()).add(ch + ":" + sender + ":" + txt);

    var blocked = ChatSync.sendChat(
        db, sm, alice, new ChatRequest(Channel.WHISPER, "Bob", "you blocked me", ""), sink);
    drain(alice, bob);
    check(blocked.status() == Status.BLOCKED && blocked.delivered() == 0, "blocked whisper rejected");
    check(!inbox.containsKey(1) && !inbox.containsKey(2), "blocked whisper not delivered or echoed");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate(
          "DELETE FROM p12_friend_relation WHERE character_id=2 AND target_name='Alice' AND relation_type='BLOCKED'");
    }
    var resumed = ChatSync.sendChat(
        db, sm, alice, new ChatRequest(Channel.WHISPER, "Bob", "unblocked hi", ""), sink);
    drain(alice, bob);
    check(resumed.status() == Status.OK && resumed.delivered() == 2, "unblocked whisper resumed");
    check(inbox.containsKey(1) && inbox.containsKey(2), "unblocked whisper delivered to recipient and sender");
  }

  private static void initBlocklistMatrixDb(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE, password_hash TEXT, publisher TEXT)");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, slot_index INTEGER, name TEXT, class_id INTEGER, level INTEGER, exp INTEGER, gold INTEGER, dia INTEGER,"
          + "part_head INTEGER, part_upper INTEGER, part_lower INTEGER, part_hand INTEGER, part_foot INTEGER, part_face INTEGER, part_eye INTEGER,"
          + "color_head INTEGER, color_upper INTEGER, color_lower INTEGER, color_hand INTEGER, color_foot INTEGER, color_face INTEGER, color_eye INTEGER, delete_at TEXT)");
      st.execute("CREATE TABLE guild_member(guild_id INTEGER, character_id INTEGER)");
      st.execute("CREATE TABLE p12_friend_relation(character_id INTEGER NOT NULL, target_name TEXT NOT NULL, relation_type TEXT NOT NULL, memo TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, target_name))");
      st.executeUpdate("INSERT INTO account VALUES(1,'Alice','h','t'),(2,'Bob','h','t'),(3,'Carol','h','t')");
      st.executeUpdate("INSERT INTO game_character VALUES(101,1,0,'Alice',1,20,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,NULL)");
      st.executeUpdate("INSERT INTO game_character VALUES(104,1,1,'AliceAlt',1,20,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,NULL)");
      st.executeUpdate("INSERT INTO game_character VALUES(102,2,0,'Bob',1,20,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,NULL)");
      st.executeUpdate("INSERT INTO game_character VALUES(105,2,1,'BobAlt',1,20,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,NULL)");
      st.executeUpdate("INSERT INTO game_character VALUES(103,3,0,'Carol',1,20,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,NULL)");
      st.executeUpdate("INSERT INTO guild_member VALUES(88,101),(88,104),(88,102),(88,105),(88,103)");
      st.executeUpdate("INSERT INTO p12_friend_relation VALUES(102,'Alice','BLOCKED','',1)");
    }
  }

  private static Session[] buildBlocklistSessions(SessionManager sm) {
    Session alice = makeSession(sm, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session aliceAlt = makeSession(sm, 104, "Alice", "TownA", "S1", 2f, 0f);
    Session bob = makeSession(sm, 102, "Bob", "TownA", "S1", 4f, 0f);
    Session bobAlt = makeSession(sm, 105, "Bob", "TownA", "S1", 6f, 0f);
    Session carol = makeSession(sm, 103, "Carol", "TownA", "S1", 8f, 0f);
    return new Session[] {alice, aliceAlt, bob, bobAlt, carol};
  }

  private static Set<Integer> sendAndCollectRecipients(
      Database db, SessionManager sm, Session sender, Channel ch, String text, Session[] all) {
    Set<Integer> received = new HashSet<>();
    ChatSync.Result res;
    if (ch == Channel.MEGAPHONE) {
      Packet pkt = ChatSync.encodeUseMegaphone(1, 0, text, "standard");
      res = ChatSync.handleUseMegaphone(db, sm, sender, pkt, (s, t, sl) -> true,
          (peer, pk) -> received.add(peer.characterId()));
    } else {
      res = ChatSync.sendChat(db, sm, sender, new ChatRequest(ch, "", text, ""),
          (peer, c, name, msg, d) -> received.add(peer.characterId()));
    }
    drain(all);
    check(res.status() == Status.OK, ch + " send expected OK, got " + res.status());
    check(res.delivered() == received.size(),
        ch + " delivered count mismatch: result=" + res.delivered() + ", actual=" + received.size());
    var audit = ChatSync.recentHistory(db, ch, 1);
    check(!audit.isEmpty() && audit.get(0).delivered() == received.size(),
        ch + " audit delivered_count mismatch: audit=" + (audit.isEmpty() ? -1 : audit.get(0).delivered())
            + ", actual=" + received.size());
    return received;
  }

  private static void assertBlockedWhisper(
      Database db, SessionManager sm, Session sender, String target, Session[] all, String label) {
    Set<Integer> received = new HashSet<>();
    var res = ChatSync.sendChat(db, sm, sender, new ChatRequest(Channel.WHISPER, target, "blocked", ""),
        (peer, c, name, msg, d) -> received.add(peer.characterId()));
    drain(all);
    check(res.status() == Status.BLOCKED && res.delivered() == 0 && received.isEmpty(),
        label + " expected BLOCKED/0, got " + res.status() + "/" + res.delivered() + "/" + received);
  }

  private static void testAccountBlocklistAllChannelsAndEdgeCases(Path tmpDir) throws Exception {
    Path blockDbPath = tmpDir.resolve("sec12-blocklist.db");
    try (Database blockDb = new Database(blockDbPath.toString())) {
      initBlocklistMatrixDb(blockDb);
      ChatSync.setPartyResolver(id -> Set.of(101, 102, 103, 104, 105));
      try {
        // 1. Bob(102) blocks Alice(101): all 5 broadcast channels exclude Bob(102) & BobAlt(105),
        //    while retaining sender(101) and Carol(103); whispers to Bob(102) & BobAlt(105) return BLOCKED.
        SessionManager sm1 = new SessionManager();
        Session[] s1 = buildBlocklistSessions(sm1);
        for (Channel ch : List.of(Channel.VILLAGE, Channel.GLOBAL, Channel.PARTY, Channel.GUILD, Channel.MEGAPHONE)) {
          Set<Integer> rx = sendAndCollectRecipients(blockDb, sm1, s1[0], ch, "hi-" + ch, s1);
          check(rx.contains(101) && rx.contains(103), ch + " must deliver to sender and Carol, got " + rx);
          check(!rx.contains(102) && !rx.contains(105), ch + " must filter Bob and BobAlt, got " + rx);
        }
        assertBlockedWhisper(blockDb, sm1, s1[0], "Bob", s1, "Alice->Bob whisper");
        assertBlockedWhisper(blockDb, sm1, s1[0], "BobAlt", s1, "Alice->BobAlt whisper");

        // 2. Soft-delete Alice(101): AliceAlt(104) still blocked for whispers and broadcasts.
        try (Connection conn = blockDb.open(); Statement st = conn.createStatement()) {
          st.executeUpdate("UPDATE game_character SET delete_at='2026-12-29T00:00:00' WHERE id=101");
        }
        SessionManager sm2 = new SessionManager();
        Session[] s2 = buildBlocklistSessions(sm2);
        assertBlockedWhisper(blockDb, sm2, s2[1], "Bob", s2, "Soft-deleted AliceAlt->Bob whisper");
        assertBlockedWhisper(blockDb, sm2, s2[1], "BobAlt", s2, "Soft-deleted AliceAlt->BobAlt whisper");
        for (Channel ch : List.of(Channel.VILLAGE, Channel.GLOBAL, Channel.PARTY, Channel.GUILD, Channel.MEGAPHONE)) {
          Set<Integer> rx = sendAndCollectRecipients(blockDb, sm2, s2[1], ch, "alt-" + ch, s2);
          check(rx.contains(104) && rx.contains(103), "soft-delete " + ch + " must deliver to AliceAlt and Carol, got " + rx);
          check(!rx.contains(102) && !rx.contains(105), "soft-delete " + ch + " must filter Bob and BobAlt, got " + rx);
        }

        // 3. Control group: Carol(103) delivers normally to Bob(102) & BobAlt(105) on all channels and whispers.
        SessionManager sm3 = new SessionManager();
        Session[] s3 = buildBlocklistSessions(sm3);
        for (Channel ch : List.of(Channel.VILLAGE, Channel.GLOBAL, Channel.PARTY, Channel.GUILD, Channel.MEGAPHONE)) {
          Set<Integer> rx = sendAndCollectRecipients(blockDb, sm3, s3[4], ch, "carol-" + ch, s3);
          check(rx.contains(102) && rx.contains(105) && rx.contains(103),
              "Carol control " + ch + " must reach Bob, BobAlt, Carol, got " + rx);
        }
        for (String target : List.of("Bob", "BobAlt")) {
          Set<Integer> rx = new HashSet<>();
          var res = ChatSync.sendChat(blockDb, sm3, s3[4], new ChatRequest(Channel.WHISPER, target, "hi", ""),
              (peer, c, name, msg, d) -> rx.add(peer.characterId()));
          drain(s3);
          check(res.status() == Status.OK && res.delivered() == 2 && rx.contains(103),
              "Carol control whisper to " + target + " must succeed, got " + res);
        }

        // 4. Unblock recovery: deleting BLOCKED restores all channels and whispers for Alice & AliceAlt.
        try (Connection conn = blockDb.open(); Statement st = conn.createStatement()) {
          st.executeUpdate("DELETE FROM p12_friend_relation WHERE character_id=102 AND target_name='Alice'");
        }
        SessionManager sm4 = new SessionManager();
        Session[] s4 = buildBlocklistSessions(sm4);
        for (Channel ch : List.of(Channel.VILLAGE, Channel.GLOBAL, Channel.PARTY, Channel.GUILD, Channel.MEGAPHONE)) {
          Set<Integer> rx = sendAndCollectRecipients(blockDb, sm4, s4[1], ch, "resumed-" + ch, s4);
          check(rx.contains(102) && rx.contains(105) && rx.contains(104),
              "unblocked " + ch + " must reach Bob and BobAlt, got " + rx);
        }
        Set<Integer> whisperRx = new HashSet<>();
        var resumedW = ChatSync.sendChat(blockDb, sm4, s4[1], new ChatRequest(Channel.WHISPER, "BobAlt", "back", ""),
            (peer, c, name, msg, d) -> whisperRx.add(peer.characterId()));
        drain(s4);
        check(resumedW.status() == Status.OK && resumedW.delivered() == 2
            && whisperRx.equals(Set.of(104, 105)), "unblocked AliceAlt->BobAlt whisper must succeed");
      } finally {
        ChatSync.setPartyResolver(null);
      }
    } finally {
      Files.deleteIfExists(blockDbPath);
    }
    testBlocklistSqlExceptionFailClosed(tmpDir);
  }

  private static void testBlocklistSqlExceptionFailClosed(Path tmpDir) throws Exception {
    Path brokenDbPath = tmpDir.resolve("sec12-broken-blocklist.db");
    try (Database brokenDb = new Database(brokenDbPath.toString())) {
      try (Connection conn = brokenDb.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE, password_hash TEXT, publisher TEXT)");
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, slot_index INTEGER, name TEXT, class_id INTEGER, level INTEGER, exp INTEGER, gold INTEGER, dia INTEGER,"
            + "part_head INTEGER, part_upper INTEGER, part_lower INTEGER, part_hand INTEGER, part_foot INTEGER, part_face INTEGER, part_eye INTEGER,"
            + "color_head INTEGER, color_upper INTEGER, color_lower INTEGER, color_hand INTEGER, color_foot INTEGER, color_face INTEGER, color_eye INTEGER)");
        // Table exists but lacks expected columns to trigger SQLException on blocklist queries.
        st.execute("CREATE TABLE p12_friend_relation(broken_only INTEGER)");
        st.executeUpdate("INSERT INTO account VALUES(1,'Alice','h','t'),(2,'Bob','h','t')");
        st.executeUpdate("INSERT INTO game_character VALUES(101,1,0,'Alice',1,20,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0)");
        st.executeUpdate("INSERT INTO game_character VALUES(102,2,0,'Bob',1,20,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0)");
      }
      SessionManager sm = new SessionManager();
      Session alice = makeSession(sm, 101, "Alice", "TownA", "S1", 0f, 0f);
      Session bob = makeSession(sm, 102, "Bob", "TownA", "S1", 4f, 0f);
      assertBlockedWhisper(brokenDb, sm, alice, "Bob", new Session[] {alice, bob}, "SQLException fail-closed whisper");
      Set<Integer> villageRx = sendAndCollectRecipients(
          brokenDb, sm, alice, Channel.VILLAGE, "fail-closed", new Session[] {alice, bob});
      check(villageRx.equals(Set.of(101)),
          "SQLException fail-closed village must retain only sender, got " + villageRx);
    } finally {
      Files.deleteIfExists(brokenDbPath);
    }
  }

  @SuppressWarnings("unchecked")
  private static void setServerTuningMute(Database db, long charId, long muteUntil) throws Exception {
    if (muteUntil <= 0L) {
      var remove = ServerTuning.class.getDeclaredMethod("remove", Database.class);
      remove.setAccessible(true);
      remove.invoke(null, db);
      return;
    }
    ServerTuning tuning = new ServerTuning();
    var mutesField = ServerTuning.class.getDeclaredField("mutes");
    mutesField.setAccessible(true);
    ((Map<Long, Long>) mutesField.get(tuning)).put(charId, muteUntil);
    var bind = ServerTuning.class.getDeclaredMethod("bind", Database.class, ServerTuning.class);
    bind.setAccessible(true);
    bind.invoke(null, db, tuning);
  }

  private static int queryAuditCount(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM chat_audit_log")) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void testAccountMuteEnforcement(Database db) throws Exception {
    long muteUntil = AdminSupport.now() + 600L;
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p9_character_mutes("
              + "character_id INTEGER PRIMARY KEY, "
              + "mute_until INTEGER NOT NULL, "
              + "updated_at INTEGER NOT NULL, "
              + "updated_by TEXT NOT NULL)");
      st.executeUpdate(
          "INSERT OR IGNORE INTO game_character VALUES("
              + "104,1,2,'AliceAlt2',1,20,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,NULL)");
      st.executeUpdate(
          "INSERT OR REPLACE INTO p9_character_mutes(character_id,mute_until,updated_at,updated_by) "
              + "VALUES(1," + muteUntil + "," + AdminSupport.now() + ",'gm')");
    }
    setServerTuningMute(db, 1L, muteUntil);
    try {
      SessionManager sm = new SessionManager();
      Session alice = makeSession(sm, 1, "Alice", "TownA", "S1", 0f, 0f);
      Session aliceAlt = makeSession(sm, 104, "Alice", "TownA", "S1", 2f, 0f);
      Session bob = makeSession(sm, 2, "Bob", "TownA", "S1", 10f, 0f);
      Session carol = makeSession(sm, 3, "Carol", "TownB", "S1", 0f, 0f);
      ChatSync.setPartyResolver(id -> (id == 1 || id == 2) ? Set.of(1, 2) : Set.of());

      Map<Integer, List<String>> inbox = new HashMap<>();
      ChatSync.ChannelDelivery sink = (p, ch, sender, txt, d) ->
          inbox.computeIfAbsent(p.characterId(), k -> new ArrayList<>()).add(ch + ":" + sender + ":" + txt);
      List<Packet> bobMegaPackets = new ArrayList<>();
      AtomicInteger verifierCalls = new AtomicInteger();
      ChatSync.MegaphoneItemVerifier countingVerifier = (s, tab, slot) -> {
        verifierCalls.incrementAndGet();
        return true;
      };
      Packet megaPkt = ChatSync.encodeUseMegaphone(1, 0, "muted megaphone", "standard");
      int auditBefore = queryAuditCount(db);

      check(ServerTuning.silenced(db, 1L) && !ServerTuning.silenced(db, 104L),
          "memory mute tracks main char 1 while alt 104 relies on account DB check");
      for (ChatRequest req : List.of(
          new ChatRequest(Channel.GLOBAL, "", "m-global", ""),
          new ChatRequest(Channel.VILLAGE, "", "m-village", ""),
          new ChatRequest(Channel.PARTY, "", "m-party", ""),
          new ChatRequest(Channel.GUILD, "", "m-guild", ""),
          new ChatRequest(Channel.WHISPER, "Bob", "m-whisper", ""))) {
        var res = ChatSync.sendChat(db, sm, alice, req, sink);
        check(res.status() == Status.MUTED && res.delivered() == 0,
            "muted Alice " + req.channel() + " must return MUTED, got " + res);
      }
      var aliceMega = ChatSync.handleUseMegaphone(
          db, sm, alice, megaPkt, countingVerifier, (p, pk) -> {
            if (p.characterId() == 2) {
              bobMegaPackets.add(pk);
            }
          });
      check(aliceMega.status() == Status.MUTED && aliceMega.delivered() == 0,
          "muted Alice megaphone must return MUTED, got " + aliceMega);

      for (ChatRequest req : List.of(
          new ChatRequest(Channel.GLOBAL, "", "alt-global", ""),
          new ChatRequest(Channel.WHISPER, "Bob", "alt-whisper", ""))) {
        var res = ChatSync.sendChat(db, sm, aliceAlt, req, sink);
        check(res.status() == Status.MUTED && res.delivered() == 0,
            "same-account alt 104 " + req.channel() + " must return MUTED, got " + res);
      }
      var altMega = ChatSync.handleUseMegaphone(
          db, sm, aliceAlt, megaPkt, countingVerifier, (p, pk) -> {
            if (p.characterId() == 2) {
              bobMegaPackets.add(pk);
            }
          });
      drain(alice, aliceAlt, bob, carol);
      check(altMega.status() == Status.MUTED && altMega.delivered() == 0,
          "same-account alt 104 megaphone must return MUTED, got " + altMega);
      check(verifierCalls.get() == 0, "muted megaphone must not invoke verifier, got " + verifierCalls.get());
      check(!inbox.containsKey(2) && bobMegaPackets.isEmpty(), "Bob must receive 0 messages/packets from muted account");
      check(queryAuditCount(db) == auditBefore, "muted attempts must not write chat_audit_log");

      // Control group: unmuted Bob can still chat, whisper, and broadcast megaphone in the same window.
      var bobGlobal = ChatSync.sendChat(db, sm, bob, new ChatRequest(Channel.GLOBAL, "", "bob ok", ""), sink);
      var bobWhisper = ChatSync.sendChat(db, sm, bob, new ChatRequest(Channel.WHISPER, "Alice", "bob hi", ""), sink);
      List<Packet> bobBroadcast = new ArrayList<>();
      var bobMega = ChatSync.handleUseMegaphone(
          db, sm, bob, ChatSync.encodeUseMegaphone(1, 0, "bob world", "standard"),
          (s, tab, slot) -> true, (p, pk) -> bobBroadcast.add(pk));
      drain(alice, aliceAlt, bob, carol);
      check(bobGlobal.status() == Status.OK && bobGlobal.delivered() == 4, "unmuted Bob global OK");
      check(bobWhisper.status() == Status.OK && bobWhisper.delivered() == 2, "unmuted Bob whisper OK");
      check(bobMega.status() == Status.OK && bobBroadcast.size() == 4, "unmuted Bob megaphone OK");

      // Expired mute must not block once memory mute is cleared.
      setServerTuningMute(db, 1L, 0L);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.executeUpdate(
            "UPDATE p9_character_mutes SET mute_until=" + (AdminSupport.now() - 10L) + " WHERE character_id=1");
      }
      var expiredMain = ChatSync.sendChat(db, sm, alice, new ChatRequest(Channel.GLOBAL, "", "expired ok", ""), sink);
      var expiredAlt = ChatSync.sendChat(db, sm, aliceAlt, new ChatRequest(Channel.WHISPER, "Bob", "alt expired", ""), sink);
      drain(alice, aliceAlt, bob, carol);
      check(expiredMain.status() == Status.OK && expiredAlt.status() == Status.OK,
          "expired mute must allow Alice main and alt");

      // Full unmute recovery: delete p9_character_mutes row and verify main + alt recover immediately.
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.executeUpdate("DELETE FROM p9_character_mutes WHERE character_id=1");
      }
      var recoveredMain = ChatSync.sendChat(db, sm, alice, new ChatRequest(Channel.GLOBAL, "", "back ok", ""), sink);
      var recoveredAlt = ChatSync.sendChat(db, sm, aliceAlt, new ChatRequest(Channel.GLOBAL, "", "alt back", ""), sink);
      List<Packet> recoveredMegaOut = new ArrayList<>();
      var recoveredMega = ChatSync.handleUseMegaphone(
          db, sm, aliceAlt, ChatSync.encodeUseMegaphone(1, 0, "alt mega ok", "standard"),
          (s, tab, slot) -> true, (p, pk) -> recoveredMegaOut.add(pk));
      drain(alice, aliceAlt, bob, carol);
      check(recoveredMain.status() == Status.OK && recoveredMain.delivered() == 4, "unmuted Alice(1) recovered");
      check(recoveredAlt.status() == Status.OK && recoveredAlt.delivered() == 4, "unmuted Alice(104) recovered");
      check(recoveredMega.status() == Status.OK && recoveredMegaOut.size() == 4, "unmuted Alice(104) megaphone recovered");
    } finally {
      setServerTuningMute(db, 1L, 0L);
    }
  }

  private static void testChatRateLimitAndMegaphone(
      Database db, SessionManager sm, Session alice, Session bob, Session carol, Session dave,
      ChatSync.ChannelDelivery sink) {
    Status last = Status.OK;
    for (int i = 0; i < 6; i++) {
      last = ChatSync.sendChat(db, sm, bob, new ChatRequest(Channel.VILLAGE, "", "msg " + i, ""),
          sink).status();
    }
    check(last == Status.RATE_LIMITED, "normal rate limit enforced at 5th msg in 5s");
    check(ChatSync.sendChat(db, sm, carol, new ChatRequest(Channel.GLOBAL, "", "x".repeat(500), ""),
        sink).status() == Status.INVALID_TEXT, "length guard");
    Signal carolOverlong = FairPlayReportBridge.lastSignal(carol);
    check(carolOverlong.kind() == Signal.Kind.PHASE
        && carolOverlong.observed() == 500.0
        && carolOverlong.allowed() == ChatSync.MAX_RAW_LENGTH,
        "overlong raw chat must trigger FairPlay PHASE signal: " + carolOverlong);
    testChatProtocolRawLengthFairPlay(db, sm, alice, bob, carol, dave, sink);

    List<Packet> worldPackets = new ArrayList<>();
    Packet megaPkt = ChatSync.encodeUseMegaphone(1, 0, "LFG Boss!", "standard");
    var rej = ChatSync.handleUseMegaphone(db, sm, carol, megaPkt, (s, t, sl) -> false, (p,
        pk) -> worldPackets.add(pk));
    check(rej.status() == Status.ITEM_REJECTED && worldPackets.isEmpty(), "megaphone verifier reject");

    var m1 = ChatSync.handleUseMegaphone(db, sm, carol, megaPkt, (s, t, sl) -> true, (p,
        pk) -> worldPackets.add(pk));
    var m2 = ChatSync.handleUseMegaphone(db, sm, carol, megaPkt, (s, t, sl) -> true, (p,
        pk) -> worldPackets.add(pk));
    var m3 = ChatSync.handleUseMegaphone(db, sm, carol, megaPkt, (s, t, sl) -> true, (p,
        pk) -> worldPackets.add(pk));
    drain(alice, bob, carol, dave);
    check(m1.status() == Status.OK && m2.status() == Status.OK && m3.status() == Status.RATE_LIMITED,
        "megaphone rate limit 2/10s");
    check(worldPackets.size() == 8 && worldPackets
        .stream().allMatch(pk -> pk.opcode() == ChatSync.OP_BROADCAST_TO_WORLD),
        "0x4E4A emitted to all 4 peers x2");

    testMegaphonePrecheckConsumableAndGpGuard(db, sm, alice, bob, carol, dave, sink);
  }

  private static void testChatProtocolRawLengthFairPlay(
      Database db, SessionManager sm, Session alice, Session bob, Session carol, Session dave,
      ChatSync.ChannelDelivery sink) {
    FairPlayReportBridge.clear(dave);
    try {
      var exact = ChatSync.sendChat(db, sm, dave,
          new ChatRequest(Channel.GLOBAL, "", "&".repeat(96), ""), sink);
      drain(alice, bob, carol, dave);
      check(exact.status() == Status.OK && exact.safeText().equals("&amp;".repeat(96))
              && FairPlayReportBridge.lastSignal(dave).equals(Signal.OK),
          "a 480-byte escaped display payload is delivered without a false protocol penalty");
      for (String raw : List.of("&".repeat(97), "&".repeat(120), "&<>".repeat(40))) {
        var oversizedDisplay = ChatSync.sendChat(db, sm, dave, new ChatRequest(Channel.GLOBAL, "", raw, ""), sink);
        drain(alice, bob, carol, dave);
        check(oversizedDisplay.status() == Status.INVALID_TEXT && oversizedDisplay.delivered() == 0
                && FairPlayReportBridge.lastSignal(dave).equals(Signal.OK),
            "oversized escaped output must be rejected by the display limit, not by the raw protocol limit");
      }

      var angles = ChatSync.sendChat(db, sm, dave,
          new ChatRequest(Channel.GLOBAL, "", "<>".repeat(60), ""), sink);
      drain(alice, bob, carol, dave);
      check(angles.status() == Status.OK && angles.safeText().equals("&lt;&gt;".repeat(60))
              && FairPlayReportBridge.lastSignal(dave).equals(Signal.OK),
          "120 angle brackets escaped to exactly 480 bytes must succeed");

      // Non-overlong invalid inputs must be rejected without triggering PHASE.
      check(ChatSync.sendChat(db, sm, dave, new ChatRequest(Channel.GLOBAL, "", "", ""), sink)
          .status() == Status.INVALID_TEXT && FairPlayReportBridge.lastSignal(dave).equals(Signal.OK),
          "empty chat rejected without PHASE");
      check(ChatSync.sendChat(db, sm, dave,
          new ChatRequest(Channel.GLOBAL, "", "a".repeat(121), ""), sink)
          .status() == Status.INVALID_TEXT && FairPlayReportBridge.lastSignal(dave).equals(Signal.OK),
          "codepoint-overlong but raw<=480 chat rejected without PHASE");
      check(ChatSync.sendChat(db, sm, dave,
          new ChatRequest(Channel.GLOBAL, "", "ok", "d".repeat(500)), sink)
          .status() == Status.INVALID_TEXT && FairPlayReportBridge.lastSignal(dave).equals(Signal.OK),
          "overlong designType with short rawText rejected without PHASE");

      // Genuine overlong raw inputs (> 480) must be rejected and observed as PHASE.
      var over500 = ChatSync.sendChat(db, sm, dave,
          new ChatRequest(Channel.GLOBAL, "", "x".repeat(500), ""), sink);
      Signal sig500 = FairPlayReportBridge.lastSignal(dave);
      check(over500.status() == Status.INVALID_TEXT
          && sig500.kind() == Signal.Kind.PHASE
          && sig500.observed() == 500.0
          && sig500.allowed() == ChatSync.MAX_RAW_LENGTH,
          "500-char raw chat must return INVALID_TEXT and PHASE(500/480): " + sig500);

      var over481Pad = ChatSync.sendChat(db, sm, dave,
          new ChatRequest(Channel.GLOBAL, "", " " + "x".repeat(480), ""), sink);
      Signal sig481 = FairPlayReportBridge.lastSignal(dave);
      check(over481Pad.status() == Status.INVALID_TEXT
          && sig481.kind() == Signal.Kind.PHASE
          && sig481.observed() == 481.0
          && sig481.allowed() == ChatSync.MAX_RAW_LENGTH,
          "481-char padded raw chat must return INVALID_TEXT and PHASE(481/480): " + sig481);
    } finally {
      FairPlayReportBridge.clear(dave);
    }
  }

  private static void testMegaphonePrecheckConsumableAndGpGuard(
      Database db, SessionManager sm, Session alice, Session bob, Session carol, Session dave,
      ChatSync.ChannelDelivery sink) {
    // 1. verifier == null -> ITEM_REJECTED and 0 frames
    List<Packet> nullOut = new ArrayList<>();
    Packet okPkt = ChatSync.encodeUseMegaphone(1, 0, "Hello World!", "standard");
    var nullRes = ChatSync.handleUseMegaphone(db, sm, alice, okPkt, null, (p, pk) -> nullOut.add(pk));
    drain(alice, bob, carol, dave);
    check(nullRes.status() == Status.ITEM_REJECTED && nullOut.isEmpty(),
        "null verifier fail-closed ITEM_REJECTED");

    // 2. Invalid text (empty, overlong, control char) -> INVALID_TEXT, verifier calls == 0
    AtomicInteger badTextCalls = new AtomicInteger();
    ChatSync.MegaphoneItemVerifier counting = (s, t, sl) -> {
      badTextCalls.incrementAndGet();
      return true;
    };
    for (String bad : List.of("", "x".repeat(500), "bad\u0007text")) {
      Packet badPkt = ChatSync.encodeUseMegaphone(1, 0, bad, "standard");
      var r = ChatSync.handleUseMegaphone(db, sm, alice, badPkt, counting, (p, pk) -> nullOut.add(pk));
      check(r.status() == Status.INVALID_TEXT, "invalid megaphone text rejected: " + bad.length());
    }
    check(badTextCalls.get() == 0 && nullOut.isEmpty(), "invalid text must not invoke verifier");

    // 3. Valid megaphone consumable (Bob slot 0, stack=3) called 3 times via real GameHandler verifier
    List<Packet> slotUpdates = new ArrayList<>();
    List<Packet> bobWorld = new ArrayList<>();
    AtomicInteger bobConsumeCalls = new AtomicInteger();
    ChatSync.MegaphoneItemVerifier realBobVerifier =
        GameHandler.megaphoneVerifier(db, (p, pk) -> slotUpdates.add(pk));
    ChatSync.MegaphoneItemVerifier trackedBob = (s, t, sl) -> {
      bobConsumeCalls.incrementAndGet();
      return realBobVerifier.consume(s, t, sl);
    };
    var b1 = ChatSync.handleUseMegaphone(db, sm, bob, okPkt, trackedBob, (p, pk) -> bobWorld.add(pk));
    var b2 = ChatSync.handleUseMegaphone(db, sm, bob, okPkt, trackedBob, (p, pk) -> bobWorld.add(pk));
    var b3 = ChatSync.handleUseMegaphone(db, sm, bob, okPkt, trackedBob, (p, pk) -> bobWorld.add(pk));
    drain(alice, bob, carol, dave);
    check(b1.status() == Status.OK && b2.status() == Status.OK && b3.status() == Status.RATE_LIMITED,
        "real megaphone 2 ok + 3rd rate-limited");
    check(bobConsumeCalls.get() == 2 && queryStackCount(db, 1001) == 1,
        "rate-limited 3rd call must not debit stack (remaining=1)");
    check(slotUpdates.size() == 2 && slotUpdates.stream().allMatch(pk -> pk.opcode() == 60812),
        "60812 slot sync emitted twice for 2 successful broadcasts");
    check(bobWorld.size() == 8, "0x4E4A emitted to 4 peers x2");

    testMegaphoneInvalidSlotAndGpBypass(db, sm, alice, bob, carol, dave, sink);
  }

  private static void testMegaphoneInvalidSlotAndGpBypass(
      Database db, SessionManager sm, Session alice, Session bob, Session carol, Session dave,
      ChatSync.ChannelDelivery sink) {
    // 4. Empty slot & non-megaphone consumable via real ConsumableUseDao must return ITEM_REJECTED
    //    and NOT consume megaphone rate-limit quota for subsequent valid broadcasts
    List<Packet> daveSlots = new ArrayList<>();
    List<Packet> daveWorld = new ArrayList<>();
    ChatSync.MegaphoneItemVerifier realDave =
        GameHandler.megaphoneVerifier(db, (p, pk) -> daveSlots.add(pk));
    Packet emptySlotPkt = ChatSync.encodeUseMegaphone(1, 5, "empty slot", "standard");
    Packet giftBoxPkt = ChatSync.encodeUseMegaphone(1, 1, "not a megaphone", "standard");
    Packet validDavePkt = ChatSync.encodeUseMegaphone(1, 0, "valid megaphone", "standard");

    var emptyRes = ChatSync.handleUseMegaphone(db, sm, dave, emptySlotPkt, realDave, (p, pk) -> daveWorld.add(pk));
    var nonMegaRes = ChatSync.handleUseMegaphone(db, sm, dave, giftBoxPkt, realDave, (p, pk) -> daveWorld.add(pk));
    check(emptyRes.status() == Status.ITEM_REJECTED && nonMegaRes.status() == Status.ITEM_REJECTED,
        "empty slot and non-megaphone slot rejected");
    check(queryStackCount(db, 1003) == 2 && daveSlots.isEmpty() && daveWorld.isEmpty(),
        "non-megaphone stack untouched and no packets sent");

    var d1 = ChatSync.handleUseMegaphone(db, sm, dave, validDavePkt, realDave, (p, pk) -> daveWorld.add(pk));
    var d2 = ChatSync.handleUseMegaphone(db, sm, dave, validDavePkt, realDave, (p, pk) -> daveWorld.add(pk));
    drain(alice, bob, carol, dave);
    check(d1.status() == Status.OK && d2.status() == Status.OK,
        "prior ITEM_REJECTED must not consume 2/10s megaphone quota");
    check(queryStackCount(db, 1002) == 0 && daveSlots.size() == 2 && daveWorld.size() == 8,
        "dave megaphone stack depleted cleanly to 0 with 2x 60812 and 8x 0x4E4A");

    // Direct DAO check on non-megaphone effect code
    var daoReject = new ConsumableUseDao(db).consumeMegaphone(4L, 1, 1, true, false);
    check(!daoReject.ok() && "UNVERIFIED_EFFECT".equals(daoReject.code()),
        "non-megaphone UseEffect fail-closed UNVERIFIED_EFFECT");

    // 5. /gp slash bypass and direct sendChat(Channel.MEGAPHONE) blocked
    List<String> gpDelivered = new ArrayList<>();
    ChatSync.ChannelDelivery gpSink = (p, ch, sender, txt, d) -> gpDelivered.add(ch + ":" + txt);
    var slashGp = ChatSync.dispatchSlashCommand(null, alice, "/gp hello", gpSink);
    var directMega = ChatSync.sendChat(
        db, sm, alice, new ChatRequest(Channel.MEGAPHONE, "", "bypass", "standard"), gpSink);
    drain(alice, bob, carol, dave);
    check(slashGp.status() != Status.OK && slashGp.delivered() == 0 && gpDelivered.isEmpty(),
        "/gp slash command must not broadcast megaphone");
    check(directMega.status() == Status.ITEM_REJECTED && directMega.delivered() == 0 && gpDelivered.isEmpty(),
        "sendChat(Channel.MEGAPHONE) must return ITEM_REJECTED");

    testMegaphoneConcurrency(db);
    testMegaphoneEmptySlotReplayAndExceptionRelease(db);
  }

  private static void testMegaphoneConcurrency(Database db) {
    // 6. 4-thread concurrent handleUseMegaphone must enforce 2/10s limit atomically
    SessionManager concSm = new SessionManager();
    Session concAlice = makeSession(concSm, 1, "Alice", "TownA", "S1", 0f, 0f);
    Packet concPkt = ChatSync.encodeUseMegaphone(1, 0, "concurrent burst", "standard");
    CountDownLatch ready = new CountDownLatch(4);
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(4);
    AtomicInteger verifierCalls = new AtomicInteger();
    AtomicInteger okCount = new AtomicInteger();
    AtomicInteger rateLimitedCount = new AtomicInteger();
    AtomicReference<Throwable> workerError = new AtomicReference<>();
    ChatSync.MegaphoneItemVerifier slowVerifier = (s, t, sl) -> {
      verifierCalls.incrementAndGet();
      try {
        Thread.sleep(40);
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
      }
      return true;
    };
    for (int i = 0; i < 4; i++) {
      new Thread(() -> {
        ready.countDown();
        try {
          start.await();
          var res = ChatSync.handleUseMegaphone(db, concSm, concAlice, concPkt, slowVerifier, (p, pk) -> {});
          if (res.status() == Status.OK) {
            okCount.incrementAndGet();
          } else if (res.status() == Status.RATE_LIMITED) {
            rateLimitedCount.incrementAndGet();
          }
        } catch (Throwable t) {
          workerError.compareAndSet(null, t);
        } finally {
          done.countDown();
        }
      }).start();
    }
    try {
      ready.await();
      start.countDown();
      done.await();
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted waiting for concurrent megaphone test", ie);
    }
    drain(concAlice);
    check(workerError.get() == null, "concurrent megaphone worker threw: " + workerError.get());
    check(okCount.get() == 2 && rateLimitedCount.get() == 2 && verifierCalls.get() == 2,
        "4-thread concurrent megaphone must allow <=2 OK and <=2 verifier calls, got ok="
            + okCount.get() + " rl=" + rateLimitedCount.get() + " calls=" + verifierCalls.get());
  }

  private static void testMegaphoneEmptySlotReplayAndExceptionRelease(Database db) {
    // 7. 10 consecutive empty-slot 0xFE79 replays must throttle after 3 verifier attempts
    SessionManager replaySm = new SessionManager();
    Session replayDave = makeSession(replaySm, 4, "Dave", "TownA", "S1", 10f, 0f);
    Packet emptyPkt = ChatSync.encodeUseMegaphone(1, 5, "empty replay", "standard");
    AtomicInteger emptyCalls = new AtomicInteger();
    ChatSync.MegaphoneItemVerifier realDave = GameHandler.megaphoneVerifier(db, (p, pk) -> {});
    ChatSync.MegaphoneItemVerifier trackedEmpty = (s, t, sl) -> {
      emptyCalls.incrementAndGet();
      return realDave.consume(s, t, sl);
    };
    int emptyRejected = 0;
    int emptyRateLimited = 0;
    for (int i = 0; i < 10; i++) {
      var res = ChatSync.handleUseMegaphone(db, replaySm, replayDave, emptyPkt, trackedEmpty, (p, pk) -> {});
      if (res.status() == Status.ITEM_REJECTED) {
        emptyRejected++;
      } else if (res.status() == Status.RATE_LIMITED) {
        emptyRateLimited++;
      }
    }
    drain(replayDave);
    check(emptyCalls.get() == 3 && emptyRejected == 3 && emptyRateLimited == 7,
        "10 empty-slot replays must cap verifier calls <=3 and rate-limit remaining 7, got calls="
            + emptyCalls.get() + " rej=" + emptyRejected + " rl=" + emptyRateLimited);

    // 8. RuntimeException in verifier.consume must release reserved quota and record 1 reject
    SessionManager exSm = new SessionManager();
    Session exAlice = makeSession(exSm, 1, "Alice", "TownA", "S1", 0f, 0f);
    Packet validPkt = ChatSync.encodeUseMegaphone(1, 0, "after error", "standard");
    boolean threw = false;
    try {
      ChatSync.handleUseMegaphone(db, exSm, exAlice, validPkt, (s, t, sl) -> {
        throw new IllegalStateException("simulated db error");
      }, (p, pk) -> {});
    } catch (IllegalStateException expectedEx) {
      threw = true;
    }
    check(threw, "verifier RuntimeException must propagate");
    var after1 = ChatSync.handleUseMegaphone(db, exSm, exAlice, validPkt, (s, t, sl) -> true, (p, pk) -> {});
    var after2 = ChatSync.handleUseMegaphone(db, exSm, exAlice, validPkt, (s, t, sl) -> true, (p, pk) -> {});
    drain(exAlice);
    check(after1.status() == Status.OK && after2.status() == Status.OK,
        "exception in verifier must release reserved megaphone quota for subsequent 2/10s calls");
  }

  private static String readWString(PacketReader r) {
    int count = r.u16();
    byte[] raw = r.bytes(count * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static String decodeBroadcastPremiumType(Packet pkt) {
    PacketReader r = new PacketReader(pkt.body());
    readWString(r);
    readWString(r);
    readWString(r);
    return readWString(r);
  }

  private static void testChatDesignTypeAndUnicodeProfanity(Database db) {
    testChatDesignTypeSanitization(db);
    testUnicodeProfanityMasking();
  }

  private static void testChatDesignTypeSanitization(Database db) {
    SessionManager sm = new SessionManager();
    Session alice = makeSession(sm, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sm, 2, "Bob", "TownA", "S1", 10f, 0f);
    List<Packet> worldPackets = new ArrayList<>();
    AtomicInteger verifierCalls = new AtomicInteger();
    ChatSync.MegaphoneItemVerifier countingVerifier = (s, t, sl) -> {
      verifierCalls.incrementAndGet();
      return true;
    };

    // 非白名单样式（含伪造横幅、HTML 注入与超长自定义串）在扣费前直接拒绝
    int auditCountBefore = ChatSync.recentHistory(db, Channel.MEGAPHONE, 100).size();
    String exact32 = "a".repeat(31) + "\uD83D\uDE00";
    for (String rejectedDesign : List.of(
        "SYSTEM_GM_BANNER", "PREMIUM_GOLD", "gold", "<font size='99'>", exact32, exact32 + "Z")) {
      Packet badPkt = ChatSync.encodeUseMegaphone(1, 0, "hello", rejectedDesign);
      var badRes = ChatSync.handleUseMegaphone(db, sm, alice, badPkt, countingVerifier,
          (p, pk) -> worldPackets.add(pk));
      drain(alice, bob);
      check(badRes.status() == Status.INVALID_TEXT && worldPackets.isEmpty(),
          "non-whitelist designType rejected with zero packets: " + rejectedDesign);
    }
    check(verifierCalls.get() == 0, "non-whitelist designType must not invoke verifier");
    check(ChatSync.recentHistory(db, Channel.MEGAPHONE, 100).size() == auditCountBefore,
        "non-whitelist designType must not write audit log");

    // 保留控制符/格式符拒绝覆盖
    for (String badDesign : List.of("a\nb", "gold\u200B", "\u202Egold", "\n", "standard\u200B", "\u202Estandard")) {
      Packet badPkt = ChatSync.encodeUseMegaphone(1, 0, "hi", badDesign);
      var badRes = ChatSync.handleUseMegaphone(db, sm, bob, badPkt, countingVerifier,
          (p, pk) -> worldPackets.add(pk));
      drain(alice, bob);
      check(badRes.status() == Status.INVALID_TEXT && worldPackets.isEmpty(),
          "control/format designType rejected with zero packets");
    }
    check(verifierCalls.get() == 0, "control/format designType must not invoke verifier");

    // 白名单样式（空串与 standard 大小写/首尾空白变体）放行并归一化
    assertMegaphoneDesign(db, sm, alice, bob, alice, "std-trim", " Standard ", "standard");
    assertMegaphoneDesign(db, sm, alice, bob, alice, "std-upper", "STANDARD", "standard");
    assertMegaphoneDesign(db, sm, alice, bob, bob, "empty-design", "", "");
    assertMegaphoneDesign(db, sm, alice, bob, bob, "blank-design", "   ", "");

    // 保留文本转义 escapeMarkup 覆盖
    check("&lt;font size='99'&gt;&amp;ok".equals(ChatSync.plain("<font size='99'>&ok")),
        "plain() must still escape HTML markup");

    // 普通频道路由校验 designType 合法性后强制清空为 ""
    List<String> deliveredDesigns = new ArrayList<>();
    ChatSync.ChannelDelivery designSink = (p, ch, sender, txt, d) -> deliveredDesigns.add(d);
    var normalStd = ChatSync.sendChat(
        db, sm, alice, new ChatRequest(Channel.GLOBAL, "", "normal std", "standard"), designSink);
    drain(alice, bob);
    check(normalStd.status() == Status.OK && deliveredDesigns.size() == 2
        && deliveredDesigns.stream().allMatch(""::equals),
        "normal channel must strip allowed designType to empty string");
    var globalHistory = ChatSync.recentHistory(db, Channel.GLOBAL, 1);
    check(!globalHistory.isEmpty() && "".equals(globalHistory.get(0).designType()),
        "normal channel audit designType must be empty");

    deliveredDesigns.clear();
    var normalSpoof = ChatSync.sendChat(
        db, sm, alice, new ChatRequest(Channel.VILLAGE, "", "normal spoof", "SYSTEM_GM_BANNER"), designSink);
    drain(alice, bob);
    check(normalSpoof.status() == Status.INVALID_TEXT && deliveredDesigns.isEmpty(),
        "normal channel must reject non-whitelist designType");
  }

  private static void assertMegaphoneDesign(
      Database db, SessionManager sm, Session alice, Session bob, Session sender,
      String msg, String rawDesign, String expectedDesign) {
    List<Packet> worldPackets = new ArrayList<>();
    Packet pkt = ChatSync.encodeUseMegaphone(1, 0, msg, rawDesign);
    var res = ChatSync.handleUseMegaphone(db, sm, sender, pkt, (s, t, sl) -> true,
        (p, pk) -> worldPackets.add(pk));
    drain(alice, bob);
    check(res.status() == Status.OK && worldPackets.size() == 2, msg + " megaphone ok");
    String wire = decodeBroadcastPremiumType(worldPackets.get(0));
    check(expectedDesign.equals(wire), msg + " normalized design on wire: expected=" + expectedDesign + " got=" + wire);
    var megaHistory = ChatSync.recentHistory(db, Channel.MEGAPHONE, 1);
    check(!megaHistory.isEmpty() && expectedDesign.equals(megaHistory.get(0).designType()),
        msg + " chat_audit_log designType normalized");
  }

  private static void testUnicodeProfanityMasking() {
    check("\u0130***".equals(ChatSync.plain("\u0130spamword")), "U+0130 profanity no OOB");
    check("\u0130***XY".equals(ChatSync.plain("\u0130spamwordXY")), "U+0130 profanity suffix intact");
    String emojiMasked = ChatSync.plain("\u0130spamword\uD83D\uDE00");
    check("\u0130***\uD83D\uDE00".equals(emojiMasked)
        && emojiMasked.codePoints().noneMatch(c -> Character.getType(c) == Character.SURROGATE),
        "U+0130 profanity emoji intact without lone surrogate");

    ChatSync.setProfanityTerms(Set.of("a+b", "[vip]"));
    try {
      check("*** and ***".equals(ChatSync.plain("A+B and [VIP]")), "regex metachar profanity literal");
    } finally {
      ChatSync.setProfanityTerms(Set.of("spamword", "cheatgold", "hacktool"));
    }
  }

  private static void testChatAccountRateLimitAndLruAntiDos(Database db, Path tmpDir)
      throws Exception {
    testCrossChannelAccountCap(db);
    testSameAccountCharacterSwitchQuota(db);
    testFullBucketLruAntiDos(tmpDir);
    testSlashMetaRateLimit(tmpDir);
  }

  private static void testCrossChannelAccountCap(Database db) {
    SessionManager sm = new SessionManager();
    Session alice = makeSession(sm, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sm, 2, "Bob", "TownA", "S1", 10f, 0f);
    Session carol = makeSession(sm, 3, "Carol", "TownB", "S1", 0f, 0f);
    Session dave = makeSession(sm, 4, "Dave", "TownB", "S1", 10f, 0f);
    ChatSync.setPartyResolver(id -> (id == 1 || id == 2) ? Set.of(1, 2) : Set.of());
    ChatSync.ChannelDelivery sink = (p, ch, sender, txt, d) -> {};
    List<ChatRequest> cycle = List.of(
        new ChatRequest(Channel.GLOBAL, "", "c-global", ""),
        new ChatRequest(Channel.VILLAGE, "", "c-village", ""),
        new ChatRequest(Channel.PARTY, "", "c-party", ""),
        new ChatRequest(Channel.GUILD, "", "c-guild", ""),
        new ChatRequest(Channel.WHISPER, "Dave", "c-whisper", ""));
    int allowed = 0;
    for (int i = 0; i < 12; i++) {
      Status st = ChatSync.sendChat(db, sm, alice, cycle.get(i % cycle.size()), sink).status();
      if (i < 8) {
        check(st == Status.OK, "cross-channel msg #" + (i + 1) + " should pass, got " + st);
        allowed++;
      } else {
        check(st == Status.RATE_LIMITED,
            "cross-channel msg #" + (i + 1) + " should be RATE_LIMITED, got " + st);
      }
    }
    drain(alice, bob, carol, dave);
    check(allowed == 8, "cross-channel 5s cap must be exactly 8, got " + allowed);
  }

  private static void testSameAccountCharacterSwitchQuota(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate("INSERT INTO game_character VALUES(101,1,1,'AliceAlt',1,20,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,NULL)");
    }
    SessionManager sm = new SessionManager();
    Session aliceA = makeSession(sm, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session aliceB = makeSession(sm, 101, "Alice", "TownA", "S1", 2f, 0f);
    Session spoofed = makeSession(sm, 2, "Alice", "TownA", "S1", 4f, 0f);
    ChatSync.ChannelDelivery sink = (p, ch, sender, txt, d) -> {};
    check(ChatSync.sendChat(db, sm, spoofed, new ChatRequest(Channel.GLOBAL, "", "spoof", ""), sink).status()
        == Status.INVALID_SENDER, "invalid sender must be rejected before quota accounting");
    for (int i = 0; i < 4; i++) {
      Status st = ChatSync.sendChat(db, sm, aliceA, new ChatRequest(Channel.GLOBAL, "", "a-" + i, ""), sink).status();
      check(st == Status.OK, "char A msg #" + (i + 1) + " should pass");
    }
    Status switched = ChatSync.sendChat(db, sm, aliceB, new ChatRequest(Channel.GLOBAL, "", "b-0", ""), sink).status();
    drain(aliceA, aliceB, spoofed);
    check(switched == Status.RATE_LIMITED,
        "switching to same-account alt must share quota and return RATE_LIMITED, got " + switched);
  }

  private static GameContext openSlashContext(Database db, Path emptyRes) throws Exception {
    db.applySchema();
    ServerConfig cfg = ServerConfig.load();
    Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(cfg, db);
  }

  private static void testFullBucketLruAntiDos(Path tmpDir) throws Exception {
    int floodCount = 4120;
    Path emptyRes = tmpDir.resolve("dos-res");
    Path dosDbPath = tmpDir.resolve("dos.db");
    Files.createDirectories(emptyRes);
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    System.setProperty("jfzr.resourceRoot", emptyRes.toString());
    try (Database dosDb = new Database(dosDbPath.toString());
         GameContext ctx = openSlashContext(dosDb, emptyRes)) {
      try (Connection conn = dosDb.open(); Statement st = conn.createStatement()) {
        st.executeUpdate("INSERT INTO account(id,login,password_hash,publisher) VALUES(1,'FreshHero','h','t'),(2,'Bob','h','t')");
        st.executeUpdate("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES(1,1,0,'FreshHero',1,20),(2,2,0,'Bob',1,20)");
      }
      ChatSync.ChannelDelivery noop = (p, ch, sender, txt, d) -> {};
      long started = System.nanoTime();
      var sharedChannel = new EmbeddedChannel();
      try {
        for (int i = 1; i <= floodCount; i++) {
          var s = new Session("dos-" + i, sharedChannel, Stage.GAME);
          s.account("dos-" + i);
          s.characterId(10000 + i);
          s.playerSerial(20000 + i);
          s.villageEntry(true);
          s.currentStage("TownA");
          Status st = ChatSync.dispatchSlashCommand(ctx, s, "/perf", noop).status();
          check(st == Status.OK, "flood bucket #" + i + " expected OK, got " + st);
        }
        sharedChannel.runPendingTasks();
      } finally {
        sharedChannel.finishAndReleaseAll();
      }
      Session fresh = makeSession(ctx.sessions(), 1, "FreshHero", "TownA", "S1", 0f, 0f);
      Session listener = makeSession(ctx.sessions(), 2, "Bob", "TownA", "S1", 5f, 0f);
      Map<Integer, List<String>> inbox = new HashMap<>();
      ChatSync.ChannelDelivery sink = (p, ch, sender, txt, d) ->
          inbox.computeIfAbsent(p.characterId(), k -> new ArrayList<>()).add(sender + ":" + txt);
      var res = ChatSync.sendChat(ctx, fresh, new ChatRequest(Channel.GLOBAL, "", "hello world", ""), sink);
      long elapsedNs = System.nanoTime() - started;
      drain(fresh, listener);
      check(elapsedNs < 4_500_000_000L,
          "flood + fresh send must finish within 5s window to exercise LRU eviction, took ms=" + (elapsedNs / 1_000_000L));
      check(res.status() == Status.OK && res.delivered() == 2,
          "fresh account after >4096 buckets must succeed, got " + res);
      check(inbox.getOrDefault(2, List.of()).contains("FreshHero:hello world"),
          "fresh account message must be delivered to peer");
    } finally {
      if (prevRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevRoot);
      }
      Files.deleteIfExists(dosDbPath);
      Files.deleteIfExists(emptyRes);
    }
  }

  private static void testSlashMetaRateLimit(Path tmpDir) throws Exception {
    Path emptyRes = tmpDir.resolve("empty-res");
    Path slashDbPath = tmpDir.resolve("slash-meta.db");
    Files.createDirectories(emptyRes);
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    System.setProperty("jfzr.resourceRoot", emptyRes.toString());
    try (Database slashDb = new Database(slashDbPath.toString());
         GameContext ctx = openSlashContext(slashDb, emptyRes)) {
      Session alice = makeSession(ctx.sessions(), 1, "Alice", "TownA", "S1", 0f, 0f);
      Session bob = makeSession(ctx.sessions(), 2, "Bob", "TownA", "S1", 5f, 0f);
      Session carol = makeSession(ctx.sessions(), 3, "Carol", "TownA", "S1", 8f, 0f);
      Map<Integer, List<String>> inbox = new HashMap<>();
      ChatSync.ChannelDelivery sink = (p, ch, sender, txt, d) ->
          inbox.computeIfAbsent(p.characterId(), k -> new ArrayList<>()).add(sender + ":" + txt);
      for (int i = 0; i < 4; i++) {
        var r = ChatSync.dispatchSlashCommand(ctx, alice, "/perf", sink);
        check(r.status() == Status.OK, "/perf #" + (i + 1) + " should pass");
      }
      var perfLimited = ChatSync.dispatchSlashCommand(ctx, alice, "/perf", sink);
      drain(alice, bob, carol);
      check(perfLimited.status() == Status.RATE_LIMITED,
          "5th /perf must return RATE_LIMITED, got " + perfLimited.status());
      check(!inbox.containsKey(2), "/perf must never leak to town peers");

      inbox.clear();
      for (int i = 0; i < 4; i++) {
        var r = ChatSync.dispatchSlashCommand(ctx, carol, "/room", sink);
        check(r.status() == Status.OK, "/room #" + (i + 1) + " should pass");
      }
      var roomLimited = ChatSync.dispatchSlashCommand(ctx, carol, "/room", sink);
      drain(alice, bob, carol);
      check(roomLimited.status() == Status.RATE_LIMITED,
          "5th /room must return RATE_LIMITED, got " + roomLimited.status());
      check(!inbox.containsKey(2), "/room must never leak to town peers");
    } finally {
      if (prevRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevRoot);
      }
      Files.deleteIfExists(slashDbPath);
      Files.deleteIfExists(emptyRes);
    }
  }

  private static void sendParty(
      PartyRuntimeService svc, Set<Integer> seen, Session s, int op, PacketWriter w) {
    seen.add(op);
    check(svc.handle(s, new Packet(op, w.toByteArray())), "party op handled: 0x" + Integer.toHexString(op));
  }

  private static void testParty17OpcodesAndDungeonSync() throws Exception {
    SessionManager sessions = new SessionManager();
    RoomInviteLobbyService rooms = new RoomInviteLobbyService();
    List<Packet> out = new ArrayList<>();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    PartyRuntimeService parties =
        new PartyRuntimeService(sessions, rooms, st -> true, (peer, pkt) -> {
          out.add(pkt);
          rxOps.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt.opcode());
        });
    Session leader = makeSession(sessions, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session member = makeSession(sessions, 2, "Bob", "TownA", "S1", 5f, 0f);
    Session applicant = makeSession(sessions, 3, "Carol", "TownA", "S1", 8f, 0f);
    Session guest = makeSession(sessions, 4, "Dave", "TownA", "S1", 12f, 0f);
    Set<Integer> seen = new HashSet<>();

    PacketWriter createW = new PacketWriter();
    PartyModels.writeWString(createW, "BossRun");
    PartyModels.writeWString(createW, "TownA");
    createW.u32(101).u32(2).u32(4);
    PartyModels.writeWString(createW, "pw");
    createW.u8(0);
    sendParty(parties, seen, leader, PartyModels.OP_C2S_REQUEST_CREATE_PARTY, createW);
    var created = parties.getMyPartyInfo(1);
    check(created != null && !created.roomCode().isEmpty(), "party created + room code bridged");

    PacketWriter invB = new PacketWriter();
    PartyModels.writeWString(invB, "Bob");
    sendParty(parties, seen, leader, PartyModels.OP_C2S_INVITE, invB);
    sendParty(parties, seen, member, PartyModels.OP_C2S_ACCEPT, new PacketWriter().u32(1));
    check(parties.getMyPartyInfo(2) == null && rxOps.get(1).contains(PartyModels.OP_S2C_CANCEL),
        "reject invite emits 0xAD82");

    sendParty(parties, seen, leader, PartyModels.OP_C2S_INVITE, invB);
    sendParty(parties, seen, member, PartyModels.OP_C2S_ACCEPT, new PacketWriter().u32(0));
    check(parties.memberIdsOf(1).equals(Set.of(1, 2)), "accept invite adds Bob");

    checkMemberReference(parties, rxOps, leader, applicant, created.partySerial());
    exercisePartyQueriesAndJoin(parties, seen, rxOps, leader, member, applicant, guest,
        created.partySerial());
    exerciseDungeonAndCleanup(parties, sessions, seen, rxOps, leader, member, applicant, guest,
        created.partySerial());
    check(seen.equals(PartyModels.PARTY_C2S_OPCODES), "expected all 17 party ops, got " + seen.size());
    testPartyCharacterUnbindAndSessionGuards();
    testEnterWaitingStateMachine();
    testPartyDungeonLifecycleClosure();
    testPartyWarpGateValidationAndConcurrency();
    testPartyInviteLifecycleTtlAndGating();
    testPartyDungeonRuntimeSyncAndConcurrency();
    testPartyBoundaryDefectFixes();
    testPartyEntryReconnectAndDropGuards();
  }

  private static void testPartyCharacterUnbindAndSessionGuards() {
    testMemberUnbindDoesNotBlockEnterWaiting();
    testLeaderUnbindTransfersLeaderAndReclaimsEmptyParty();
    testCharSelectSessionRejectsInvite();
    testStartEnterWaitingPrunesStaleGhostMember();
    testSameAccountDisplacementSwitchCharAndCharSelect();
    testSameAccountDisplacementViaGameHandlerOnDisconnect();
    testSameCharReconnectDisconnectDoesNotKickActiveSession();
    testTransferLeaderOfflineRejectedAndGhostLeaderSelfHealing();
    testCancelEnterWaitingOfflineLeaderSelfHealing();
    testAcceptJoinOfflineLeaderSelfHealing();
    testSetLootRuleOfflineLeaderSelfHealing();
    testDisbandPartyOfflineLeaderSelfHealing();
    testRespondInviteOfflineLeaderSelfHealing();
    testConcurrentLeaderDisconnectAndTeammateOps();
    testConcurrentLeaderDisconnectAndFourGatedOps();
  }

  private static void testMemberUnbindDoesNotBlockEnterWaiting() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(sessions, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> rxOps.computeIfAbsent(peer.characterId(),
            k -> new ArrayList<>()).add(pkt.opcode()));
    Session alice = makeSession(sessions, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 2, "Bob", "TownA", "S1", 5f, 0f);
    check(parties.createParty(alice, "Run1", "TownA", 101, "Stage1", 1, 4, "", false).status()
        == PartyModels.Status.OK, "case1 create party");
    check(parties.invite(alice, "Bob").status() == PartyModels.Status.OK, "case1 invite Bob");
    check(parties.respondInvite(bob, 0).status() == PartyModels.Status.OK, "case1 Bob accept");
    rxOps.clear();
    // Bob unbinds before characterId is reset to -1 while Bob is NOT ready.
    parties.onCharacterUnbind(bob);
    bob.characterId(-1);
    check(parties.getMyPartyInfo(2) == null, "case1 Bob removed from party");
    check(parties.memberIdsOf(1).equals(Set.of(1)), "case1 only Alice remains");
    check(rxOps.getOrDefault(1, List.of()).contains(PartyModels.OP_S2C_LEAVE),
        "case1 Alice received OP_S2C_LEAVE");
    check(parties.setReady(alice, true).status() == PartyModels.Status.OK, "case1 Alice ready");
    check(parties.handle(alice, new Packet(PartyModels.OP_C2S_START_ENTER_WAITING,
        new PacketWriter().u32(1).toByteArray())), "case1 start enter waiting handled");
    check(rxOps.getOrDefault(1, List.of()).contains(PartyModels.OP_S2C_COMPLETE_ENTER_WAITING),
        "case1 Alice received OP_S2C_COMPLETE_ENTER_WAITING");
  }

  private static void testLeaderUnbindTransfersLeaderAndReclaimsEmptyParty() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(sessions, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> rxOps.computeIfAbsent(peer.characterId(),
            k -> new ArrayList<>()).add(pkt.opcode()));
    Session alice = makeSession(sessions, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 2, "Bob", "TownA", "S1", 5f, 0f);
    Session carol = makeSession(sessions, 3, "Carol", "TownA", "S1", 8f, 0f);
    var created = parties.createParty(alice, "Run2", "TownA", 101, "Stage1", 1, 4, "", false);
    int partySerial = created.party().partySerial();
    check(parties.invite(alice, "Bob").status() == PartyModels.Status.OK, "case2 invite Bob");
    check(parties.respondInvite(bob, 0).status() == PartyModels.Status.OK, "case2 Bob accept");
    parties.onCharacterUnbind(alice);
    alice.characterId(-1);
    var afterLeaderUnbind = parties.getPartyInfo(partySerial);
    check(afterLeaderUnbind != null && afterLeaderUnbind.leaderCharId() == 2,
        "case2 leader transferred to Bob");
    check(rxOps.getOrDefault(2, List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
        "case2 Bob received OP_S2C_SET_LEADER");
    var joinRes = parties.requestJoinParty(carol, "Bob", "");
    check(joinRes.status() == PartyModels.Status.OK,
        "case2 Carol requestJoinParty no longer TARGET_OFFLINE, got " + joinRes.status());
    parties.onCharacterUnbind(bob);
    bob.characterId(-1);
    check(parties.getPartyInfo(partySerial) == null, "case2 empty party reclaimed");
  }

  private static void testCharSelectSessionRejectsInvite() {
    SessionManager sessions = new SessionManager();
    PartyRuntimeService parties = new PartyRuntimeService(sessions, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> {});
    Session alice = makeSession(sessions, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session dave = makeSession(sessions, 4, "Dave", "TownA", "S1", 12f, 0f);
    check(parties.createParty(alice, "Run3", "TownA", 101, "Stage1", 1, 4, "", false).status()
        == PartyModels.Status.OK, "case3 create party");
    dave.characterId(-1);
    check(parties.invite(alice, "Dave").status() == PartyModels.Status.TARGET_OFFLINE,
        "case3 char-select session returns TARGET_OFFLINE");
    check(parties.respondInvite(dave, 0).status() == PartyModels.Status.NO_PENDING_INVITE,
        "case3 no pending invite recorded for characterId -1");
  }

  private static void testStartEnterWaitingPrunesStaleGhostMember() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(sessions, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> rxOps.computeIfAbsent(peer.characterId(),
            k -> new ArrayList<>()).add(pkt.opcode()));
    Session alice = makeSession(sessions, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 2, "Bob", "TownA", "S1", 5f, 0f);
    check(parties.createParty(alice, "Run4", "TownA", 101, "Stage1", 1, 4, "", false).status()
        == PartyModels.Status.OK, "case4 create party");
    check(parties.invite(alice, "Bob").status() == PartyModels.Status.OK, "case4 invite Bob");
    check(parties.respondInvite(bob, 0).status() == PartyModels.Status.OK, "case4 Bob accept");
    check(parties.setReady(alice, true).status() == PartyModels.Status.OK, "case4 Alice ready");
    // Simulate abnormal stale ghost member whose session switched character without unbinding.
    bob.characterId(200);
    rxOps.clear();
    var startRes = parties.startEnterWaiting(alice, 1);
    check(startRes.status() == PartyModels.Status.OK,
        "case4 stale ghost pruned and enter waiting succeeded, got " + startRes.status());
    check(parties.getMyPartyInfo(2) == null && parties.memberIdsOf(1).equals(Set.of(1)),
        "case4 ghost member cleaned from party");
    check(rxOps.getOrDefault(1, List.of()).contains(PartyModels.OP_S2C_LEAVE),
        "case4 Alice received OP_S2C_LEAVE for pruned ghost");
    check(rxOps.getOrDefault(1, List.of()).contains(PartyModels.OP_S2C_COMPLETE_ENTER_WAITING),
        "case4 Alice received OP_S2C_COMPLETE_ENTER_WAITING");
  }

  private static void testSameAccountDisplacementSwitchCharAndCharSelect() {
    // Scenario A1: same-account displacement switching to another character (101 -> 104).
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(sessions, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> rxOps.computeIfAbsent(peer.characterId(),
            k -> new ArrayList<>()).add(pkt.opcode()));
    Session aliceOld = makeSession(sessions, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 102, "Bob", "TownA", "S1", 5f, 0f);
    check(sessions.claimAccountOwnership(aliceOld) == null, "A1 aliceOld claims ownership");
    var created = parties.createParty(aliceOld, "RunA1", "TownA", 101, "Stage1", 1, 4, "", false);
    check(created.status() == PartyModels.Status.OK, "A1 create party");
    int partySerial = created.party().partySerial();
    check(parties.invite(aliceOld, "Bob").status() == PartyModels.Status.OK, "A1 invite Bob");
    check(parties.respondInvite(bob, 0).status() == PartyModels.Status.OK, "A1 Bob accept");
    rxOps.clear();

    Session aliceAlt = makeSession(sessions, 104, "Alice", "TownA", "S1", 1f, 0f);
    check(sessions.claimAccountOwnership(aliceAlt) == aliceOld, "A1 aliceAlt displaces aliceOld");
    aliceOld.revoke();
    check(!sessions.releaseAccountOwnership(aliceOld), "A1 evicted old session owned=false");
    parties.onDisconnect(aliceOld);

    check(parties.getMyPartyInfo(101) == null, "A1 old char 101 removed from party");
    var after = parties.getPartyInfo(partySerial);
    check(after != null && after.leaderCharId() == 102, "A1 Bob promoted to leader");
    check(rxOps.getOrDefault(102, List.of()).contains(PartyModels.OP_S2C_LEAVE),
        "A1 Bob received OP_S2C_LEAVE");
    check(rxOps.getOrDefault(102, List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
        "A1 Bob received OP_S2C_SET_LEADER");
    check(parties.setReady(bob, true).status() == PartyModels.Status.OK, "A1 Bob setReady");
    check(parties.startEnterWaiting(bob, 1).status() == PartyModels.Status.OK,
        "A1 Bob startEnterWaiting succeeds after leader promotion");

    // Scenario A2: same-account displacement staying on character select (charId=-1).
    SessionManager sm2 = new SessionManager();
    Map<Integer, List<Integer>> rx2 = new HashMap<>();
    PartyRuntimeService parties2 = new PartyRuntimeService(sm2, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> rx2.computeIfAbsent(peer.characterId(),
            k -> new ArrayList<>()).add(pkt.opcode()));
    Session aOld2 = makeSession(sm2, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session b2 = makeSession(sm2, 102, "Bob", "TownA", "S1", 5f, 0f);
    sm2.claimAccountOwnership(aOld2);
    int serial2 = parties2.createParty(aOld2, "RunA2", "TownA", 101, "Stage1", 1, 4, "", false)
        .party().partySerial();
    parties2.invite(aOld2, "Bob");
    parties2.respondInvite(b2, 0);
    rx2.clear();

    Session aCharSelect = new Session("s-charselect", new EmbeddedChannel(), Stage.GAME);
    aCharSelect.account("Alice");
    aCharSelect.characterId(-1);
    sm2.add(aCharSelect);
    check(sm2.claimAccountOwnership(aCharSelect) == aOld2, "A2 charSelect displaces aOld2");
    aOld2.revoke();
    check(!sm2.releaseAccountOwnership(aOld2), "A2 evicted old session owned=false");
    parties2.onDisconnect(aOld2);
    check(parties2.getMyPartyInfo(101) == null, "A2 old char 101 removed on char-select displacement");
    check(parties2.getPartyInfo(serial2).leaderCharId() == 102, "A2 Bob promoted to leader");
  }

  private static void testSameAccountDisplacementViaGameHandlerOnDisconnect() {
    Path dir = null;
    try {
      dir = Files.createTempDirectory("jfzr-party-gh-");
      Path dbPath = dir.resolve("party-gh.db");
      Path resDir = Files.isDirectory(Path.of("resource-minimal"))
          ? Path.of("resource-minimal")
          : Path.of("../resource-minimal");
      ServerConfig base = ServerConfig.load();
      ServerConfig config = new ServerConfig(
          base.bindAddress(), base.worldStatusPort(), base.gatewayPort(), base.gamePort(),
          dbPath.toString(), resDir.toAbsolutePath().toString(), base.frameMode(), base.frameDumpLimit(),
          base.worldName(), base.worldStatusText(), base.advertiseHost(), base.logLevel(),
          base.worldStatusReplyEnabled(), base.worldStatusReplyOp(), base.handshakeReplyEnabled(),
          base.loginBatchReplayEnabled(), base.loginBatchReplyIndices(), base.autoAdvanceEnabled(),
          base.autoAdvanceSec(), base.roleListFrom(), base.roleListTo(), base.keepAliveSec(),
          base.keepAliveEnabled(), base.worldStatusPushHex(), base.soloBalance());
      try (Database gameDb = new Database(dbPath.toString(), config.soloBalance())) {
        gameDb.applySchema();
        try (Connection conn = gameDb.open(); Statement st = conn.createStatement()) {
          st.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
          st.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, Id TEXT,"
              + " _parent_table TEXT, _parent_row_id TEXT, _ordinal INTEGER)");
        }
        Constructor<GameContext> ctor =
            GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
        ctor.setAccessible(true);
        try (GameContext ctx = ctor.newInstance(config, gameDb)) {
          GameHandler handler = new GameHandler(ctx);
          Field partyField = GameHandler.class.getDeclaredField("partyService");
          partyField.setAccessible(true);
          PartyRuntimeService partyService = (PartyRuntimeService) partyField.get(handler);
          Session aliceOld = makeSession(ctx.sessions(), 101, "Alice", "TownA", "S1", 0f, 0f);
          Session bob = makeSession(ctx.sessions(), 102, "Bob", "TownA", "S1", 5f, 0f);
          ctx.sessions().claimAccountOwnership(aliceOld);
          int serial = partyService.createParty(aliceOld, "GHRun", "TownA", 101, "Stage1", 1, 4, "", false)
              .party().partySerial();
          partyService.invite(aliceOld, "Bob");
          partyService.respondInvite(bob, 0);

          Session aliceAlt = makeSession(ctx.sessions(), 104, "Alice", "TownB", "S1", 1f, 0f);
          check(ctx.sessions().claimAccountOwnership(aliceAlt) == aliceOld, "GH aliceAlt displaces aliceOld");
          aliceOld.revoke();
          handler.onDisconnect(aliceOld);

          check(partyService.getMyPartyInfo(101) == null,
              "GH owned=false disconnect still removes old char 101 from party");
          check(partyService.getPartyInfo(serial) != null
                  && partyService.getPartyInfo(serial).leaderCharId() == 102,
              "GH owned=false disconnect promotes Bob to leader");
          check(partyService.setReady(bob, true).status() == PartyModels.Status.OK, "GH Bob ready");
          check(partyService.startEnterWaiting(bob, 1).status() == PartyModels.Status.OK,
              "GH Bob startEnterWaiting OK");
        }
      }
    } catch (Exception ex) {
      throw new AssertionError("testSameAccountDisplacementViaGameHandlerOnDisconnect failed", ex);
    } finally {
      if (dir != null) {
        try {
          Files.deleteIfExists(dir.resolve("party-gh.db"));
          Files.deleteIfExists(dir);
        } catch (Exception ignored) {
        }
      }
    }
  }

  private static void testSameCharReconnectDisconnectDoesNotKickActiveSession() {
    // Scenario B: same-account same-character reconnect (101 -> 101).
    SessionManager sessions = new SessionManager();
    PartyRuntimeService parties = new PartyRuntimeService(sessions, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> {});
    Session oldSess = makeSession(sessions, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session newSess = makeSession(sessions, 101, "Alice", "TownB", "S1", 0f, 0f);
    check(sessions.claimAccountOwnership(oldSess) == null, "B oldSess claims ownership");
    check(sessions.claimAccountOwnership(newSess) == oldSess, "B newSess displaces oldSess");
    oldSess.revoke();

    check(parties.createParty(newSess, "ReconnectParty", "TownB", 101, "Stage1", 1, 4, "", true).status()
        == PartyModels.Status.OK, "B newSess creates party");
    parties.onDisconnect(oldSess);
    check(parties.memberIdsOf(101).contains(101),
        "B displaced oldSess disconnect must not kick active same-char newSess");

    newSess.revoke();
    parties.onDisconnect(newSess);
    check(parties.getMyPartyInfo(101) == null, "B active newSess disconnect removes party membership");
  }

  private static void testTransferLeaderOfflineRejectedAndGhostLeaderSelfHealing() {
    // Scenario C1: transferLeader to revoked/inactive member returns TARGET_OFFLINE (code 2).
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(sessions, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> rxOps.computeIfAbsent(peer.characterId(),
            k -> new ArrayList<>()).add(pkt.opcode()));
    Session alice = makeSession(sessions, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 2, "Bob", "TownA", "S1", 5f, 0f);
    Session carol = makeSession(sessions, 3, "Carol", "TownA", "S1", 8f, 0f);
    int partySerial = parties.createParty(alice, "RunC1", "TownA", 101, "Stage1", 1, 4, "", false)
        .party().partySerial();
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);
    bob.revoke();
    var transferRes = parties.transferLeader(alice, "Bob");
    check(transferRes.status() == PartyModels.Status.TARGET_OFFLINE && transferRes.code() == 2,
        "C1 transferLeader to revoked member returns TARGET_OFFLINE(2), got " + transferRes.status());
    check(parties.getPartyInfo(partySerial).leaderCharId() == 1, "C1 Alice remains leader");

    // Scenario C2: Alice leaves when only offline ghost Bob remains -> empty party reclaimed.
    parties.leave(alice);
    check(parties.getPartyInfo(partySerial) == null && parties.getMyPartyInfo(2) == null,
        "C2 leave with only offline ghost reclaims empty party");

    // Scenario C3: leader revoked without disconnect callback self-heals on startEnterWaiting.
    SessionManager sm2 = new SessionManager();
    Map<Integer, List<Integer>> rx2 = new HashMap<>();
    PartyRuntimeService parties2 = new PartyRuntimeService(sm2, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> rx2.computeIfAbsent(peer.characterId(),
            k -> new ArrayList<>()).add(pkt.opcode()));
    Session a2 = makeSession(sm2, 11, "Alice", "TownA", "S1", 0f, 0f);
    Session b2 = makeSession(sm2, 12, "Bob", "TownA", "S1", 5f, 0f);
    int serial2 = parties2.createParty(a2, "RunC3", "TownA", 101, "Stage1", 1, 4, "", false)
        .party().partySerial();
    parties2.invite(a2, "Bob");
    parties2.respondInvite(b2, 0);
    parties2.setReady(b2, true);
    rx2.clear();
    a2.revoke(); // Abnormal inactivity without disconnect callback.
    var startRes = parties2.startEnterWaiting(b2, 1);
    check(startRes.status() == PartyModels.Status.OK,
        "C3 Bob startEnterWaiting self-heals offline leader, got " + startRes.status());
    check(parties2.getMyPartyInfo(11) == null && parties2.getPartyInfo(serial2).leaderCharId() == 12,
        "C3 ghost leader pruned and Bob promoted");
    check(rx2.getOrDefault(12, List.of()).contains(PartyModels.OP_S2C_LEAVE)
            && rx2.getOrDefault(12, List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
        "C3 Bob received OP_S2C_LEAVE and OP_S2C_SET_LEADER");

    // Scenario C4: leader channel closed without disconnect callback self-heals on requestJoinParty.
    SessionManager sm3 = new SessionManager();
    Map<Integer, List<Integer>> rx3 = new HashMap<>();
    PartyRuntimeService parties3 = new PartyRuntimeService(sm3, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> rx3.computeIfAbsent(peer.characterId(),
            k -> new ArrayList<>()).add(pkt.opcode()));
    Session a3 = makeSession(sm3, 21, "Alice", "TownA", "S1", 0f, 0f);
    Session b3 = makeSession(sm3, 22, "Bob", "TownA", "S1", 5f, 0f);
    Session c3 = makeSession(sm3, 23, "Carol", "TownA", "S1", 8f, 0f);
    int serial3 = parties3.createParty(a3, "RunC4", "TownA", 101, "Stage1", 1, 4, "", false)
        .party().partySerial();
    parties3.invite(a3, "Bob");
    parties3.respondInvite(b3, 0);
    rx3.clear();
    ((EmbeddedChannel) a3.channel()).finishAndReleaseAll(); // Channel inactive without disconnect callback.
    var joinRes = parties3.requestJoinParty(c3, "Bob", "");
    check(joinRes.status() == PartyModels.Status.OK,
        "C4 Carol requestJoinParty self-heals offline leader, got " + joinRes.status());
    check(parties3.getMyPartyInfo(21) == null && parties3.getPartyInfo(serial3).leaderCharId() == 22,
        "C4 ghost leader pruned and Bob promoted");
    check(rx3.getOrDefault(22, List.of()).contains(PartyModels.OP_S2C_LEAVE)
            && rx3.getOrDefault(22, List.of()).contains(PartyModels.OP_S2C_SET_LEADER)
            && rx3.getOrDefault(22, List.of()).contains(PartyModels.OP_S2C_ON_JOIN_PARTY),
        "C4 Bob received LEAVE, SET_LEADER, and ON_JOIN_PARTY");
    check(carol.characterId() == 3, "C1 unused carol sanity");
  }

  private static void testConcurrentLeaderDisconnectAndTeammateOps() {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      for (int round = 0; round < 50; round++) {
        SessionManager sessions = new SessionManager();
        PartyRuntimeService parties = new PartyRuntimeService(sessions, new RoomInviteLobbyService(),
            st -> true, (peer, pkt) -> {});
        Session alice = makeSession(sessions, 101, "Alice", "TownA", "S1", 0f, 0f);
        Session bob = makeSession(sessions, 102, "Bob", "TownA", "S1", 5f, 0f);
        Session carol = makeSession(sessions, 103, "Carol", "TownA", "S1", 8f, 0f);
        int serial = parties.createParty(alice, "Race" + round, "TownA", 101, "Stage1", 1, 4, "", false)
            .party().partySerial();
        parties.invite(alice, "Bob");
        parties.respondInvite(bob, 0);
        parties.invite(alice, "Carol");
        parties.respondInvite(carol, 0);
        parties.setReady(bob, true);
        parties.setReady(carol, true);

        alice.revoke();
        CountDownLatch start = new CountDownLatch(1);
        final int r = round;
        Future<?> t1 = pool.submit(() -> {
          try {
            start.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          parties.onDisconnect(alice);
        });
        Future<?> t2 = pool.submit(() -> {
          try {
            start.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          if ((r & 1) == 0) {
            parties.startEnterWaiting(bob, 1);
          } else {
            parties.kick(bob, "Carol");
          }
        });
        start.countDown();
        t1.get(5, TimeUnit.SECONDS);
        t2.get(5, TimeUnit.SECONDS);

        check(parties.getMyPartyInfo(101) == null, "race round " + round + ": Alice removed");
        var snap = parties.getPartyInfo(serial);
        check(snap != null, "race round " + round + ": party still alive with online teammates");
        check(snap.leaderCharId() == 102, "race round " + round + ": Bob is unique online leader");
        for (var m : snap.members()) {
          check(parties.getMyPartyInfo(m.characterId()) != null
                  && parties.getMyPartyInfo(m.characterId()).partySerial() == serial,
              "race round " + round + ": byMember consistent for " + m.characterId());
        }
      }
    } catch (Exception ex) {
      throw new AssertionError("testConcurrentLeaderDisconnectAndTeammateOps failed", ex);
    } finally {
      pool.shutdownNow();
    }
  }

  private static void testCancelEnterWaitingOfflineLeaderSelfHealing() {
    // 1. Successor Bob cancels enterWaiting after Alice silently revokes (must not auto-start dungeon).
    SessionManager sm1 = new SessionManager();
    Map<Integer, List<Integer>> rx1 = new HashMap<>();
    PartyRuntimeService p1 = new PartyRuntimeService(sm1, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> rx1.computeIfAbsent(peer.characterId(),
            k -> new ArrayList<>()).add(pkt.opcode()));
    Session alice1 = makeSession(sm1, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob1 = makeSession(sm1, 2, "Bob", "TownA", "S1", 5f, 0f);
    int serial1 = p1.createParty(alice1, "CancelHeal1", "TownA", 101, "Stage1", 1, 4, "", false)
        .party().partySerial();
    p1.invite(alice1, "Bob");
    p1.respondInvite(bob1, 0);
    p1.setReady(bob1, true);
    check(p1.startEnterWaiting(alice1, 1).status() == PartyModels.Status.NOT_READY,
        "cancelHeal1 enters waiting while Alice unready");
    rx1.clear();
    alice1.revoke();

    var cancelRes = p1.cancelEnterWaiting(bob1);
    check(cancelRes.status() == PartyModels.Status.OK && "CANCELLED".equals(cancelRes.message()),
        "cancelHeal1 Bob self-heals and cancels waiting, got " + cancelRes);
    var after1 = p1.getPartyInfo(serial1);
    check(after1 != null && after1.leaderCharId() == 2 && !after1.enterWaiting()
            && !memberReady(after1, 2) && p1.getMyPartyInfo(1) == null,
        "cancelHeal1 Alice pruned, Bob leader, waiting & ready cleared");
    check(p1.dungeonSync().snapshot(serial1) == null,
        "cancelHeal1 must not accidentally launch dungeon on offline leader prune");
    List<Integer> bobOps1 = rx1.getOrDefault(2, List.of());
    int idxLeave = bobOps1.indexOf(PartyModels.OP_S2C_LEAVE);
    int idxLeader = bobOps1.indexOf(PartyModels.OP_S2C_SET_LEADER);
    int idxCancel = bobOps1.indexOf(PartyModels.OP_S2C_CANCEL_ENTER_WAITING);
    check(idxLeave >= 0 && idxLeader > idxLeave && idxCancel > idxLeader,
        "cancelHeal1 broadcast order LEAVE -> SET_LEADER -> CANCEL_ENTER_WAITING, got " + bobOps1);

    // 2. Non-successor Carol triggers self-heal to Bob, gets LEADER_ONLY, waiting stays true.
    SessionManager sm2 = new SessionManager();
    Map<Integer, List<Integer>> rx2 = new HashMap<>();
    PartyRuntimeService p2 = new PartyRuntimeService(sm2, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> rx2.computeIfAbsent(peer.characterId(),
            k -> new ArrayList<>()).add(pkt.opcode()));
    Session alice2 = makeSession(sm2, 11, "Alice", "TownA", "S1", 0f, 0f);
    Session bob2 = makeSession(sm2, 12, "Bob", "TownA", "S1", 5f, 0f);
    Session carol2 = makeSession(sm2, 13, "Carol", "TownA", "S1", 8f, 0f);
    int serial2 = p2.createParty(alice2, "CancelHeal2", "TownA", 101, "Stage1", 1, 4, "", false)
        .party().partySerial();
    p2.invite(alice2, "Bob");
    p2.respondInvite(bob2, 0);
    p2.invite(alice2, "Carol");
    p2.respondInvite(carol2, 0);
    p2.startEnterWaiting(alice2, 1);
    rx2.clear();
    alice2.revoke();

    var nonSucc = p2.cancelEnterWaiting(carol2);
    check(nonSucc.status() == PartyModels.Status.LEADER_ONLY && nonSucc.code() == 3,
        "cancelHeal2 non-successor Carol gets LEADER_ONLY, got " + nonSucc);
    var after2 = p2.getPartyInfo(serial2);
    check(after2 != null && after2.leaderCharId() == 12 && after2.enterWaiting(),
        "cancelHeal2 Bob promoted and waiting kept true");
    check(rx2.getOrDefault(12, List.of()).contains(PartyModels.OP_S2C_LEAVE)
            && rx2.getOrDefault(12, List.of()).contains(PartyModels.OP_S2C_SET_LEADER)
            && !rx2.getOrDefault(12, List.of()).contains(PartyModels.OP_S2C_CANCEL_ENTER_WAITING),
        "cancelHeal2 Bob received handover without cancel frame");

    // 3. All inactive -> NOT_IN_PARTY and empty party reclaimed.
    bob2.revoke();
    carol2.revoke();
    var allDead = p2.cancelEnterWaiting(bob2);
    check(allDead.status() == PartyModels.Status.NOT_IN_PARTY && allDead.code() == 1
            && p2.getPartyInfo(serial2) == null && p2.getMyPartyInfo(12) == null,
        "cancelHeal3 all-inactive reclaims empty party and returns NOT_IN_PARTY(1)");
  }

  private static void testAcceptJoinOfflineLeaderSelfHealing() {
    // 1. Successor Bob approves Carol's pending join after Alice revokes.
    SessionManager sm1 = new SessionManager();
    Map<Integer, List<Packet>> rx1 = new HashMap<>();
    PartyRuntimeService p1 = new PartyRuntimeService(sm1, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> rx1.computeIfAbsent(peer.characterId(),
            k -> new ArrayList<>()).add(pkt));
    Session alice1 = makeSession(sm1, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob1 = makeSession(sm1, 2, "Bob", "TownA", "S1", 5f, 0f);
    Session carol1 = makeSession(sm1, 3, "Carol", "TownA", "S1", 8f, 0f);
    int serial1 = p1.createParty(alice1, "AccHeal1", "TownA", 101, "Stage1", 1, 4, "", false)
        .party().partySerial();
    p1.invite(alice1, "Bob");
    p1.respondInvite(bob1, 0);
    check(p1.requestJoinParty(carol1, "Alice", "").status() == PartyModels.Status.OK,
        "accHeal1 Carol requests join");
    rx1.clear();
    alice1.revoke();

    var accRes = p1.acceptJoinParty(bob1, "Carol", true);
    check(accRes.status() == PartyModels.Status.OK && "JOINED".equals(accRes.message()),
        "accHeal1 Bob self-heals and accepts Carol, got " + accRes);
    check(p1.getMyPartyInfo(1) == null && p1.getPartyInfo(serial1).leaderCharId() == 2
            && p1.memberIdsOf(2).equals(Set.of(2, 3)),
        "accHeal1 Alice pruned, Bob leader, Carol joined");
    List<Integer> bobOps = rx1.getOrDefault(2, List.of()).stream().map(Packet::opcode).toList();
    int iLeave = bobOps.indexOf(PartyModels.OP_S2C_LEAVE);
    int iLead = bobOps.indexOf(PartyModels.OP_S2C_SET_LEADER);
    int iAcc = bobOps.indexOf(PartyModels.OP_S2C_ACCEPT_JOIN_PARTY_RESULT);
    int iAdd = bobOps.indexOf(PartyModels.OP_S2C_ADD);
    check(iLeave >= 0 && iLead > iLeave && iAcc > iLead && iAdd > iAcc,
        "accHeal1 Bob frame order LEAVE -> SET_LEADER -> ACCEPT_RESULT -> ADD, got " + bobOps);
    Packet accPkt = rx1.get(2).get(iAcc);
    check(new PacketReader(accPkt.body()).u32() == 0, "accHeal1 ACCEPT_JOIN_PARTY_RESULT code=0");

    // 2. Full 2-member party frees slot when offline Alice is pruned, allowing Carol to join.
    SessionManager sm2 = new SessionManager();
    PartyRuntimeService p2 = new PartyRuntimeService(sm2, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> {});
    Session alice2 = makeSession(sm2, 11, "Alice", "TownA", "S1", 0f, 0f);
    Session bob2 = makeSession(sm2, 12, "Bob", "TownA", "S1", 5f, 0f);
    Session carol2 = makeSession(sm2, 13, "Carol", "TownA", "S1", 8f, 0f);
    int serial2 = p2.createParty(alice2, "AccHealFull", "TownA", 101, "Stage1", 1, 2, "", false)
        .party().partySerial();
    check(p2.requestJoinParty(carol2, "Alice", "").status() == PartyModels.Status.OK,
        "accHeal2 Carol queues join while 1/2");
    p2.invite(alice2, "Bob");
    p2.respondInvite(bob2, 0); // Party now full 2/2.
    alice2.revoke();
    var fullAcc = p2.acceptJoinParty(bob2, "Carol", true);
    check(fullAcc.status() == PartyModels.Status.OK && "JOINED".equals(fullAcc.message())
            && p2.memberIdsOf(12).equals(Set.of(12, 13))
            && p2.getPartyInfo(serial2).leaderCharId() == 12,
        "accHeal2 pruned Alice frees slot so Carol joins full party, got " + fullAcc);

    // 3. Non-successor Carol gets LEADER_ONLY, Bob promoted, pending join preserved; all-inactive -> NOT_IN_PARTY(1).
    SessionManager sm3 = new SessionManager();
    Map<Integer, List<Integer>> rx3 = new HashMap<>();
    PartyRuntimeService p3 = new PartyRuntimeService(sm3, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> rx3.computeIfAbsent(peer.characterId(),
            k -> new ArrayList<>()).add(pkt.opcode()));
    Session alice3 = makeSession(sm3, 21, "Alice", "TownA", "S1", 0f, 0f);
    Session bob3 = makeSession(sm3, 22, "Bob", "TownA", "S1", 5f, 0f);
    Session carol3 = makeSession(sm3, 23, "Carol", "TownA", "S1", 8f, 0f);
    Session dave3 = makeSession(sm3, 24, "Dave", "TownA", "S1", 12f, 0f);
    int serial3 = p3.createParty(alice3, "AccHeal3", "TownA", 101, "Stage1", 1, 4, "", false)
        .party().partySerial();
    p3.invite(alice3, "Bob");
    p3.respondInvite(bob3, 0);
    p3.invite(alice3, "Carol");
    p3.respondInvite(carol3, 0);
    check(p3.requestJoinParty(dave3, "Alice", "").status() == PartyModels.Status.OK,
        "accHeal3 Dave requests join");
    rx3.clear();
    alice3.revoke();
    var carolDeny = p3.acceptJoinParty(carol3, "Dave", true);
    check(carolDeny.status() == PartyModels.Status.LEADER_ONLY && carolDeny.code() == 3,
        "accHeal3 non-successor Carol gets LEADER_ONLY(3), got " + carolDeny);
    check(p3.getPartyInfo(serial3).leaderCharId() == 22 && p3.getMyPartyInfo(24) == null
            && rx3.getOrDefault(22, List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
        "accHeal3 Bob promoted and Dave not yet joined");
    check(p3.acceptJoinParty(bob3, "Dave", true).status() == PartyModels.Status.OK
            && p3.getMyPartyInfo(24) != null,
        "accHeal3 preserved pending join approved by new leader Bob");

    bob3.revoke();
    carol3.revoke();
    dave3.revoke();
    var deadAcc = p3.acceptJoinParty(carol3, "Nobody", true);
    check(deadAcc.status() == PartyModels.Status.NOT_IN_PARTY && deadAcc.code() == 1
            && p3.getPartyInfo(serial3) == null,
        "accHeal4 all-inactive returns NOT_IN_PARTY(1) and reclaims party");
  }

  private static void testSetLootRuleOfflineLeaderSelfHealing() {
    // Leader succession changes the recipient, not the rule locked for the current dungeon.
    SessionManager sm1 = new SessionManager();
    Map<Integer, List<Integer>> rx1 = new HashMap<>();
    PartyRuntimeService p1 = new PartyRuntimeService(sm1, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> rx1.computeIfAbsent(peer.characterId(),
            k -> new ArrayList<>()).add(pkt.opcode()));
    Session alice1 = makeSession(sm1, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob1 = makeSession(sm1, 2, "Bob", "TownA", "S1", 5f, 0f);
    int serial1 = p1.createParty(alice1, "LootHeal1", "TownA", 101, "Stage1", 1, 4, "", false)
        .party().partySerial();
    p1.invite(alice1, "Bob");
    p1.respondInvite(bob1, 0);
    p1.setReady(alice1, true);
    p1.setReady(bob1, true);
    check(p1.setLootRule(alice1, LootRule.LEADER_MASTER).status() == PartyModels.Status.OK,
        "lootHeal1 leader sets master loot before entry");
    check(p1.startEnterWaiting(alice1, 1).status() == PartyModels.Status.OK, "lootHeal1 start run");
    rx1.clear();
    alice1.revoke();

    var lootRes = p1.setLootRule(bob1, LootRule.FREE_FOR_ALL);
    check(lootRes.status() == PartyModels.Status.INVALID_STATE && lootRes.code() == 9
        && "RUN_IN_PROGRESS".equals(lootRes.message()),
        "lootHeal1 Bob succeeds as leader; the active run keeps master loot, got " + lootRes);
    var snap1 = p1.getPartyInfo(serial1);
    check(snap1 != null && snap1.leaderCharId() == 2 && snap1.lootRule() == LootRule.LEADER_MASTER,
        "lootHeal1 party updated to Bob + LEADER_MASTER");
    var drop = p1.dungeonSync().assignDrop(serial1, "heal-drop-1", "Relic_Heal", 1, 2);
    check(drop != null && drop.rule() == LootRule.LEADER_MASTER && drop.ownerCharId() == 2,
        "lootHeal1 dungeonSync assigns LEADER_MASTER drop to new leader Bob, got " + drop);
    check(!rx1.getOrDefault(2, List.of()).contains(PartyModels.OP_S2C_PARTY_INFO_RESULT),
        "lootHeal1 denying the active-run rule change must not announce a new rule");
    check(p1.dungeonSync().completeRun(serial1).completed(), "lootHeal1 complete master run");
    var nextRule = p1.setLootRule(bob1, LootRule.FREE_FOR_ALL);
    check(nextRule.status() == PartyModels.Status.OK && "LOOT_RULE_UPDATED".equals(nextRule.message())
        && nextRule.party().lootRule() == LootRule.FREE_FOR_ALL,
        "lootHeal1 Bob, the surviving leader, sets the next run's rule");
    List<Integer> bobOps = rx1.getOrDefault(2, List.of());
    int iLeave = bobOps.indexOf(PartyModels.OP_S2C_LEAVE);
    int iLead = bobOps.indexOf(PartyModels.OP_S2C_SET_LEADER);
    int iInfo = bobOps.indexOf(PartyModels.OP_S2C_PARTY_INFO_RESULT);
    check(iLeave >= 0 && iLead > iLeave && iInfo > iLead,
        "lootHeal1 broadcast order LEAVE -> SET_LEADER -> PARTY_INFO, got " + bobOps);

    // 2. Non-successor Carol gets LEADER_ONLY, Bob promoted, loot rule unchanged; all-inactive -> NOT_IN_PARTY.
    SessionManager sm2 = new SessionManager();
    Map<Integer, List<Integer>> rx2 = new HashMap<>();
    PartyRuntimeService p2 = new PartyRuntimeService(sm2, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> rx2.computeIfAbsent(peer.characterId(),
            k -> new ArrayList<>()).add(pkt.opcode()));
    Session alice2 = makeSession(sm2, 11, "Alice", "TownA", "S1", 0f, 0f);
    Session bob2 = makeSession(sm2, 12, "Bob", "TownA", "S1", 5f, 0f);
    Session carol2 = makeSession(sm2, 13, "Carol", "TownA", "S1", 8f, 0f);
    int serial2 = p2.createParty(alice2, "LootHeal2", "TownA", 101, "Stage1", 1, 4, "", false)
        .party().partySerial();
    p2.invite(alice2, "Bob");
    p2.respondInvite(bob2, 0);
    p2.invite(alice2, "Carol");
    p2.respondInvite(carol2, 0);
    rx2.clear();
    alice2.revoke();

    var carolLoot = p2.setLootRule(carol2, LootRule.LEADER_MASTER);
    check(carolLoot.status() == PartyModels.Status.LEADER_ONLY && carolLoot.code() == 3,
        "lootHeal2 Carol gets LEADER_ONLY(3), got " + carolLoot);
    var snap2 = p2.getPartyInfo(serial2);
    check(snap2.leaderCharId() == 12 && snap2.lootRule() == LootRule.FREE_FOR_ALL
            && !rx2.getOrDefault(12, List.of()).contains(PartyModels.OP_S2C_PARTY_INFO_RESULT)
            && rx2.getOrDefault(12, List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
        "lootHeal2 Bob promoted, loot rule unchanged, no PARTY_INFO broadcast");

    bob2.revoke();
    carol2.revoke();
    var deadLoot = p2.setLootRule(bob2, LootRule.ROUND_ROBIN);
    check(deadLoot.status() == PartyModels.Status.NOT_IN_PARTY && deadLoot.code() == 1
            && p2.getPartyInfo(serial2) == null,
        "lootHeal3 all-inactive returns NOT_IN_PARTY(1) and reclaims party");
  }

  private static void testDisbandPartyOfflineLeaderSelfHealing() {
    // 1. 2-member party: Alice revokes, sole survivor Bob disbands -> cleaned, no duplicate LEAVE.
    SessionManager sm1 = new SessionManager();
    Map<Integer, List<Integer>> rx1 = new HashMap<>();
    PartyRuntimeService p1 = new PartyRuntimeService(sm1, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> rx1.computeIfAbsent(peer.characterId(),
            k -> new ArrayList<>()).add(pkt.opcode()));
    Session alice1 = makeSession(sm1, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob1 = makeSession(sm1, 2, "Bob", "TownA", "S1", 5f, 0f);
    Session carol1 = makeSession(sm1, 3, "Carol", "TownA", "S1", 8f, 0f);
    int serial1 = p1.createParty(alice1, "Disband1", "TownA", 101, "Stage1", 1, 4, "", false)
        .party().partySerial();
    p1.invite(alice1, "Bob");
    p1.respondInvite(bob1, 0);
    p1.requestJoinParty(carol1, "Alice", "");
    p1.setReady(alice1, true);
    p1.setReady(bob1, true);
    p1.startEnterWaiting(alice1, 1);
    rx1.clear();
    alice1.revoke();

    var dis1 = p1.disbandParty(bob1);
    check(dis1.status() == PartyModels.Status.OK && "DISBANDED".equals(dis1.message()),
        "disband1 sole survivor Bob disbands, got " + dis1);
    check(p1.getPartyInfo(serial1) == null && p1.getMyPartyInfo(1) == null
            && p1.getMyPartyInfo(2) == null && p1.dungeonSync().snapshot(serial1) == null,
        "disband1 party, byMember, dungeonSync all cleared");
    List<Integer> bobOps1 = rx1.getOrDefault(2, List.of());
    check(java.util.Collections.frequency(bobOps1, PartyModels.OP_S2C_LEAVE) == 2
            && bobOps1.indexOf(PartyModels.OP_S2C_LEAVE) < bobOps1.indexOf(PartyModels.OP_S2C_SET_LEADER)
            && bobOps1.lastIndexOf(PartyModels.OP_S2C_LEAVE) > bobOps1.indexOf(PartyModels.OP_S2C_SET_LEADER),
        "disband1 Bob receives LEAVE(Alice) -> SET_LEADER(Bob) -> LEAVE(Bob) with no duplicate, got " + bobOps1);

    // 2. 3-member party: Alice revokes, Bob disbands -> 3 LEAVE total (1 pruned + 2 disband).
    SessionManager sm2 = new SessionManager();
    Map<Integer, List<Integer>> rx2 = new HashMap<>();
    PartyRuntimeService p2 = new PartyRuntimeService(sm2, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> rx2.computeIfAbsent(peer.characterId(),
            k -> new ArrayList<>()).add(pkt.opcode()));
    Session alice2 = makeSession(sm2, 11, "Alice", "TownA", "S1", 0f, 0f);
    Session bob2 = makeSession(sm2, 12, "Bob", "TownA", "S1", 5f, 0f);
    Session carol2 = makeSession(sm2, 13, "Carol", "TownA", "S1", 8f, 0f);
    int serial2 = p2.createParty(alice2, "Disband2", "TownA", 101, "Stage1", 1, 4, "", false)
        .party().partySerial();
    p2.invite(alice2, "Bob");
    p2.respondInvite(bob2, 0);
    p2.invite(alice2, "Carol");
    p2.respondInvite(carol2, 0);
    rx2.clear();
    alice2.revoke();

    var dis2 = p2.disbandParty(bob2);
    check(dis2.status() == PartyModels.Status.OK && p2.getPartyInfo(serial2) == null
            && p2.getMyPartyInfo(11) == null && p2.getMyPartyInfo(12) == null
            && p2.getMyPartyInfo(13) == null,
        "disband2 3-member disband clears all state");
    check(java.util.Collections.frequency(rx2.getOrDefault(12, List.of()), PartyModels.OP_S2C_LEAVE) == 3,
        "disband2 Bob receives 3 LEAVE frames total (no duplicate for Alice)");

    // 3. 3-member party: Alice revokes, non-successor Carol gets LEADER_ONLY, party survives; all-inactive -> NOT_IN_PARTY.
    SessionManager sm3 = new SessionManager();
    Map<Integer, List<Integer>> rx3 = new HashMap<>();
    PartyRuntimeService p3 = new PartyRuntimeService(sm3, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> rx3.computeIfAbsent(peer.characterId(),
            k -> new ArrayList<>()).add(pkt.opcode()));
    Session alice3 = makeSession(sm3, 21, "Alice", "TownA", "S1", 0f, 0f);
    Session bob3 = makeSession(sm3, 22, "Bob", "TownA", "S1", 5f, 0f);
    Session carol3 = makeSession(sm3, 23, "Carol", "TownA", "S1", 8f, 0f);
    int serial3 = p3.createParty(alice3, "Disband3", "TownA", 101, "Stage1", 1, 4, "", false)
        .party().partySerial();
    p3.invite(alice3, "Bob");
    p3.respondInvite(bob3, 0);
    p3.invite(alice3, "Carol");
    p3.respondInvite(carol3, 0);
    rx3.clear();
    alice3.revoke();

    var dis3 = p3.disbandParty(carol3);
    check(dis3.status() == PartyModels.Status.LEADER_ONLY && dis3.code() == 3,
        "disband3 Carol gets LEADER_ONLY(3), got " + dis3);
    check(p3.getPartyInfo(serial3) != null && p3.getPartyInfo(serial3).leaderCharId() == 22
            && rx3.getOrDefault(22, List.of()).contains(PartyModels.OP_S2C_LEAVE)
            && rx3.getOrDefault(22, List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
        "disband3 party survives with Bob promoted and broadcast");

    rx3.clear();
    bob3.revoke();
    carol3.revoke();
    var dis4 = p3.disbandParty(bob3);
    check(dis4.status() == PartyModels.Status.NOT_IN_PARTY && dis4.code() == 1
            && p3.getPartyInfo(serial3) == null && rx3.isEmpty(),
        "disband4 all-inactive returns NOT_IN_PARTY(1), reclaims party, no broadcast");
  }

  private static void testRespondInviteOfflineLeaderSelfHealing() {
    // 1. Single-member party: Alice invites Carol, Alice revokes -> Carol accept destroys zombie party & gets PARTY_NOT_FOUND.
    SessionManager sm1 = new SessionManager();
    PartyRuntimeService p1 = new PartyRuntimeService(sm1, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> {});
    Session alice1 = makeSession(sm1, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session carol1 = makeSession(sm1, 3, "Carol", "TownA", "S1", 8f, 0f);
    int serial1 = p1.createParty(alice1, "InvHeal1", "TownA", 101, "Stage1", 1, 4, "", false)
        .party().partySerial();
    p1.invite(alice1, "Carol");
    alice1.revoke();

    var res1 = p1.respondInvite(carol1, 0);
    check(res1.status() == PartyModels.Status.PARTY_NOT_FOUND && res1.code() == 1
            && p1.getPartyInfo(serial1) == null && p1.getMyPartyInfo(3) == null,
        "invHeal1 single-member offline party destroyed and returns PARTY_NOT_FOUND(1), got " + res1);

    // 2. Multi-member party: Alice+Bob, Alice invites Carol, Alice revokes -> Bob promoted & broadcast, Carol gets LEADER_CHANGED.
    SessionManager sm2 = new SessionManager();
    Map<Integer, List<Integer>> rx2 = new HashMap<>();
    PartyRuntimeService p2 = new PartyRuntimeService(sm2, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) -> rx2.computeIfAbsent(peer.characterId(),
            k -> new ArrayList<>()).add(pkt.opcode()));
    Session alice2 = makeSession(sm2, 11, "Alice", "TownA", "S1", 0f, 0f);
    Session bob2 = makeSession(sm2, 12, "Bob", "TownA", "S1", 5f, 0f);
    Session carol2 = makeSession(sm2, 13, "Carol", "TownA", "S1", 8f, 0f);
    int serial2 = p2.createParty(alice2, "InvHeal2", "TownA", 101, "Stage1", 1, 4, "", false)
        .party().partySerial();
    p2.invite(alice2, "Bob");
    p2.respondInvite(bob2, 0);
    p2.invite(alice2, "Carol");
    rx2.clear();
    alice2.revoke();

    var res2 = p2.respondInvite(carol2, 0);
    check(res2.status() == PartyModels.Status.INVALID_STATE && res2.code() == 9
            && "LEADER_CHANGED".equals(res2.message()) && p2.getMyPartyInfo(13) == null,
        "invHeal2 multi-member offline leader returns INVALID_STATE(LEADER_CHANGED), got " + res2);
    check(p2.getPartyInfo(serial2).leaderCharId() == 12 && p2.getMyPartyInfo(11) == null
            && rx2.getOrDefault(12, List.of()).contains(PartyModels.OP_S2C_LEAVE)
            && rx2.getOrDefault(12, List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
        "invHeal2 Bob promoted and received LEAVE + SET_LEADER");

    // 3. Expired invite must NOT trigger reconciliation on target party.
    SessionManager sm3 = new SessionManager();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    Map<Integer, List<Integer>> rx3 = new HashMap<>();
    PartyRuntimeService p3 = makePartyServiceWithClock(sm3,
        (peer, pkt) -> rx3.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt.opcode()),
        clockNs::get);
    Session alice3 = makeSession(sm3, 21, "Alice", "TownA", "S1", 0f, 0f);
    Session bob3 = makeSession(sm3, 22, "Bob", "TownA", "S1", 5f, 0f);
    Session carol3 = makeSession(sm3, 23, "Carol", "TownA", "S1", 8f, 0f);
    int serial3 = p3.createParty(alice3, "InvHeal3", "TownA", 101, "Stage1", 1, 4, "", false)
        .party().partySerial();
    p3.invite(alice3, "Bob");
    p3.respondInvite(bob3, 0);
    p3.invite(alice3, "Carol");
    clockNs.addAndGet(PartyModels.INVITE_TTL_NS + 1L);
    rx3.clear();
    alice3.revoke();

    var res3 = p3.respondInvite(carol3, 0);
    check(res3.status() == PartyModels.Status.NO_PENDING_INVITE
            && "INVITE_EXPIRED".equals(res3.message()) && p3.getMyPartyInfo(23) == null,
        "invHeal3 expired invite returns NO_PENDING_INVITE(INVITE_EXPIRED), got " + res3);
    check(p3.getPartyInfo(serial3).leaderCharId() == 21
            && !rx3.getOrDefault(22, List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
        "invHeal3 expired invite must not trigger target party reconciliation");
  }

  private static void testConcurrentLeaderDisconnectAndFourGatedOps() {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      for (int round = 0; round < 50; round++) {
        SessionManager sessions = new SessionManager();
        PartyRuntimeService parties = new PartyRuntimeService(sessions, new RoomInviteLobbyService(),
            st -> true, (peer, pkt) -> {});
        Session alice = makeSession(sessions, 101, "Alice", "TownA", "S1", 0f, 0f);
        Session bob = makeSession(sessions, 102, "Bob", "TownA", "S1", 5f, 0f);
        Session carol = makeSession(sessions, 103, "Carol", "TownA", "S1", 8f, 0f);
        int serial = parties.createParty(alice, "Race4-" + round, "TownA", 101, "Stage1", 1, 4, "", false)
            .party().partySerial();
        parties.invite(alice, "Bob");
        parties.respondInvite(bob, 0);
        int mode = round % 4;
        if (mode == 0) {
          parties.setReady(bob, true);
          parties.startEnterWaiting(alice, 1);
        } else if (mode == 1) {
          parties.requestJoinParty(carol, "Alice", "");
        }

        alice.revoke();
        CountDownLatch start = new CountDownLatch(1);
        Future<?> t1 = pool.submit(() -> {
          awaitLatch(start);
          parties.onDisconnect(alice);
        });
        Future<?> t2 = pool.submit(() -> {
          awaitLatch(start);
          switch (mode) {
            case 0 -> parties.cancelEnterWaiting(bob);
            case 1 -> parties.acceptJoinParty(bob, "Carol", true);
            case 2 -> parties.setLootRule(bob, LootRule.LEADER_MASTER);
            default -> parties.disbandParty(bob);
          }
        });
        start.countDown();
        t1.get(5, TimeUnit.SECONDS);
        t2.get(5, TimeUnit.SECONDS);

        check(parties.getMyPartyInfo(101) == null, "race4 round " + round + ": Alice removed");
        var snap = parties.getPartyInfo(serial);
        if (mode == 3) {
          check(snap == null && parties.getMyPartyInfo(102) == null,
              "race4 round " + round + ": disband cleared party and Bob byMember");
        } else {
          check(snap != null && snap.leaderCharId() == 102,
              "race4 round " + round + ": Bob is unique online leader");
          for (var m : snap.members()) {
            var byM = parties.getMyPartyInfo(m.characterId());
            check(byM != null && byM.partySerial() == serial,
                "race4 round " + round + ": byMember consistent for " + m.characterId());
          }
        }
      }
    } catch (Exception ex) {
      throw new AssertionError("testConcurrentLeaderDisconnectAndFourGatedOps failed", ex);
    } finally {
      pool.shutdownNow();
    }
  }

  private static int joinNotices(Map<Integer, List<Integer>> received, int id) {
    return java.util.Collections.frequency(received.getOrDefault(id, List.of()),
        PartyModels.OP_S2C_ON_JOIN_PARTY);
  }

  private static void checkMemberReference(PartyRuntimeService parties, Map<Integer,
      List<Integer>> received,
      Session leader, Session applicant, int partySerial) {
    int atLeader = joinNotices(received, leader.characterId());
    int atMember = joinNotices(received, 2);
    var nonLeaderRes = parties.requestJoinParty(applicant, "Bob", "pw");
    check(nonLeaderRes.status() == PartyModels.Status.INVALID_TARGET && nonLeaderRes.code() == 6,
        "non-leader member reference must be rejected with INVALID_TARGET");
    check(joinNotices(received, leader.characterId()) == atLeader
        && joinNotices(received, 2) == atMember,
        "rejected non-leader join must not push 0x860F");
    var result = parties.requestJoinParty(applicant, "Alice", "pw");
    check(result.code() == 0, "leader reference did not resolve an existing party");
    check(joinNotices(received, leader.characterId()) == atLeader + 1 && joinNotices(received,
        2) == atMember,
        "ordinary join notice did not reach the current leader");
    parties.acceptJoinParty(leader, "Carol", false);
    var visible = parties.listParties("TownA", 101, 0, 1);
    check(visible.size() == 1 && visible.get(0).partySerial() == partySerial, "first filtered party page");
    check(parties.listParties("TownA", 101, 1, 1).isEmpty(), "second filtered party page");
    check(parties.listParties("OtherTown", 101, 0, 1).isEmpty(), "unrelated region appeared");
  }

  private static void exercisePartyQueriesAndJoin(
      PartyRuntimeService parties, Set<Integer> seen, Map<Integer, List<Integer>> rxOps,
      Session leader, Session member, Session applicant, Session guest, int partySerial) {
    sendParty(parties, seen, leader, PartyModels.OP_C2S_REQUEST_PLAYER_LIST_FOR_INVITE, new PacketWriter());
    check(rxOps.get(1).contains(PartyModels.OP_S2C_PLAYER_LIST_FOR_INVITE_RESULT), "0xFE29 sent");
    PacketWriter listW = new PacketWriter().u32(10).u32(0).u8(0);
    PartyModels.writeWString(listW, "");
    listW.u32(0);
    PartyModels.writeWString(listW, "TownA");
    listW.u32(101);
    sendParty(parties, seen, applicant, PartyModels.OP_C2S_REQUEST_PARTY_INFO_LIST, listW);
    sendParty(parties, seen, applicant, PartyModels.OP_C2S_REQUEST_PARTY_INFO, new PacketWriter()
        .u32(partySerial));
    sendParty(parties, seen, leader, PartyModels.OP_C2S_REQUEST_MY_PARTY_INFO, new PacketWriter());
    check(rxOps.get(3).contains(PartyModels.OP_S2C_PARTY_INFO_LIST_RESULT), "0x1691 sent");
    check(rxOps.get(3).contains(PartyModels.OP_S2C_PARTY_INFO_RESULT), "0x901F sent");

    PacketWriter editW = new PacketWriter().u32(partySerial);
    PartyModels.writeWString(editW, "UpdatedRun");
    PartyModels.writeWString(editW, "TownA");
    editW.u32(101).u32(3).u32(4);
    PartyModels.writeWString(editW, "pw2");
    editW.u8(0);
    sendParty(parties, seen, leader, PartyModels.OP_C2S_REQUEST_CHANGE_PARTY_INFO, editW);
    check(rxOps.get(1).contains(PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT), "0x8175 sent");

    PacketWriter joinBad = new PacketWriter();
    PartyModels.writeWString(joinBad, "Alice");
    PartyModels.writeWString(joinBad, "wrong");
    sendParty(parties, seen, applicant, PartyModels.OP_C2S_REQUEST_JOIN_PARTY, joinBad);
    check(parties.getMyPartyInfo(3) == null, "wrong password rejected");

    PacketWriter joinOk = new PacketWriter();
    PartyModels.writeWString(joinOk, "Alice");
    PartyModels.writeWString(joinOk, "pw2");
    sendParty(parties, seen, applicant, PartyModels.OP_C2S_REQUEST_JOIN_PARTY, joinOk);
    PacketWriter accJoin = new PacketWriter().u32(0);
    PartyModels.writeWString(accJoin, "Carol");
    sendParty(parties, seen, leader, PartyModels.OP_C2S_ACCEPT_JOIN_PARTY, accJoin);
    check(parties.memberIdsOf(1).equals(Set.of(1, 2, 3)), "Carol joined via 0x6FCB/0x77D2");

    check(parties.setLootRule(leader, LootRule.ROUND_ROBIN).status() == PartyModels.Status.OK,
        "set loot rule");
    exerciseCancelEnterWaitingGuards(parties, seen, rxOps, leader, member, partySerial);

    PacketWriter warpW = new PacketWriter().u8(1);
    PartyModels.writeWString(warpW, "GATE_1");
    sendParty(parties, seen, leader, PartyModels.OP_C2S_STEP_IN_WARP_GATE, warpW);
    check(rxOps.get(2).contains(PartyModels.OP_S2C_STEP_IN_WARP_GATE), "0x7B67 sent");
    sendParty(parties, seen, leader, PartyModels.OP_C2S_CHANGE_ENTER_WAITING_STATE, new PacketWriter()
        .u8(1));
    sendParty(parties, seen, member, PartyModels.OP_C2S_CHANGE_ENTER_WAITING_STATE, new PacketWriter()
        .u8(1));
    sendParty(parties, seen, applicant, PartyModels.OP_C2S_CHANGE_ENTER_WAITING_STATE, new PacketWriter()
        .u8(1));
    sendParty(parties, seen, leader, PartyModels.OP_C2S_START_ENTER_WAITING, new PacketWriter().u32(1));
    check(rxOps.get(3).contains(PartyModels.OP_S2C_COMPLETE_ENTER_WAITING), "0xD68F sent");
    var postStart = parties.getPartyInfo(partySerial);
    check(postStart != null && !postStart.enterWaiting()
        && postStart.members().stream().noneMatch(PartyModels.MemberSnapshot::ready),
        "sync fast path resets enterWaiting and member ready");
    check(guest.characterId() == 4, "Dave present");
  }

  private static boolean memberReady(PartyModels.PartySnapshot snap, int charId) {
    return snap.members().stream()
        .filter(m -> m.characterId() == charId)
        .findFirst()
        .orElseThrow()
        .ready();
  }

  private static int cancelWaitingNotices(Map<Integer, List<Integer>> rxOps, int charId) {
    return java.util.Collections.frequency(
        rxOps.getOrDefault(charId, List.of()), PartyModels.OP_S2C_CANCEL_ENTER_WAITING);
  }

  private static void exerciseCancelEnterWaitingGuards(
      PartyRuntimeService parties, Set<Integer> seen, Map<Integer, List<Integer>> rxOps,
      Session leader, Session member, int partySerial) {
    sendParty(parties, seen, leader, PartyModels.OP_C2S_CHANGE_ENTER_WAITING_STATE,
        new PacketWriter().u8(1));
    sendParty(parties, seen, member, PartyModels.OP_C2S_CHANGE_ENTER_WAITING_STATE,
        new PacketWriter().u8(1));
    sendParty(parties, seen, leader, PartyModels.OP_C2S_START_ENTER_WAITING,
        new PacketWriter().u32(1));
    var waiting = parties.getPartyInfo(partySerial);
    check(waiting.enterWaiting() && memberReady(waiting, 1) && memberReady(waiting, 2)
        && !memberReady(waiting, 3), "party entered waiting with leader and member ready");

    int cancelBefore = cancelWaitingNotices(rxOps, 2);
    var nonLeaderRes = parties.cancelEnterWaiting(member);
    var afterNonLeader = parties.getPartyInfo(partySerial);
    check(nonLeaderRes.status() == PartyModels.Status.LEADER_ONLY && nonLeaderRes.code() == 3,
        "non-leader cancelEnterWaiting rejected with LEADER_ONLY");
    check(cancelWaitingNotices(rxOps, 2) == cancelBefore && afterNonLeader.enterWaiting()
        && memberReady(afterNonLeader, 1) && memberReady(afterNonLeader, 2),
        "non-leader cancelEnterWaiting did not broadcast 0x79B2 or clear ready");

    sendParty(parties, seen, leader, PartyModels.OP_C2S_CANCEL_ENTER_WAITING, new PacketWriter());
    var afterCancel = parties.getPartyInfo(partySerial);
    check(cancelWaitingNotices(rxOps, 2) == cancelBefore + 1, "0x79B2 sent");
    check(!afterCancel.enterWaiting() && !memberReady(afterCancel, 1)
        && !memberReady(afterCancel, 2) && !memberReady(afterCancel, 3),
        "leader cancelEnterWaiting reset waiting state and all ready flags");

    sendParty(parties, seen, leader, PartyModels.OP_C2S_CHANGE_ENTER_WAITING_STATE,
        new PacketWriter().u8(1));
    check(parties.cancelEnterWaiting(member).status() == PartyModels.Status.LEADER_ONLY,
        "non-leader in non-waiting state still rejected with LEADER_ONLY");
    var notWaitingRes = parties.cancelEnterWaiting(leader);
    var afterNotWaiting = parties.getPartyInfo(partySerial);
    check(notWaitingRes.status() == PartyModels.Status.INVALID_STATE && notWaitingRes.code() == 9
        && "NOT_WAITING".equals(notWaitingRes.message()),
        "leader cancelEnterWaiting outside waiting state rejected with INVALID_STATE");
    check(cancelWaitingNotices(rxOps, 2) == cancelBefore + 1 && memberReady(afterNotWaiting, 1),
        "non-waiting cancelEnterWaiting did not broadcast 0x79B2 or clear ready");
  }

  private static void exerciseDungeonAndCleanup(
      PartyRuntimeService parties, SessionManager sessions, Set<Integer> seen,
      Map<Integer, List<Integer>> rxOps, Session leader, Session member, Session applicant,
          Session guest, int partySerial) {
    List<String> events = new ArrayList<>();
    PartyDungeonSync ds = parties.dungeonSync();
    ds.setListener(new PartyDungeonSync.DungeonEventListener() {
      @Override public void onWaveChanged(PartyDungeonSync.RunSnapshot run,
          int w) { events.add("wave:" + w); }
      @Override public void onMonsterHpChanged(PartyDungeonSync.RunSnapshot run,
          PartyDungeonSync.MonsterHpSnapshot m, int atk) { events.add("hp:" + m.hp()); }
      @Override public void onDropAssigned(PartyDungeonSync.RunSnapshot run,
          PartyDungeonSync.DropAssignment drop) { events.add("drop:" + drop.ownerCharId()); }
      @Override public void onRunCompleted(PartyDungeonSync.RunSnapshot run) { events.add("done"); }
    });
    check(ds.advanceWave(partySerial, 2, Map.of(9001, 500L)) != null, "wave 2 started");
    var hit1 = ds.applyMonsterDamage(partySerial, 9001, 300L, 1);
    var hit2 = ds.applyMonsterDamage(partySerial, 9001, 400L, 2);
    check(hit1.hp() == 200L && hit2.dead() && hit2.hp() == 0L, "monster hp clamp & death");
    var d1 = ds.assignDrop(partySerial, "drop-1", "Sword_A", 1, 1);
    var d1Dup = ds.assignDrop(partySerial, "drop-1", "Sword_A", 1, 2);
    var d2 = ds.assignDrop(partySerial, "drop-2", "Potion_A", 2, 1);
    check(d1.ownerCharId() == 1 && d1Dup.ownerCharId() == 1 && d2.ownerCharId() == 2,
        "round-robin + idempotent drop");
    check(ds.completeRun(partySerial).completed(), "dungeon run completed");
    parties.syncMemberInfo(member, 750L, 1000L, 200, 500, 21, 2);
    var pSnap = parties.getPartyInfo(partySerial);
    check(ds.broadcastMemberPosition(sessions, pSnap, leader, 12f, 0f, 3f, (p,
        pk) -> rxOps.get(p.characterId()).add(pk.opcode())) == 2, "0x05C5 broadcast");
    check(ds.broadcastMemberVillage(sessions, pSnap, leader, "TownA", (p,
        pk) -> rxOps.get(p.characterId()).add(pk.opcode())) == 2, "0x56A4 broadcast");
    check(rxOps.get(2).contains(PartyModels.OP_S2C_MEMBER_SYNC_POSITION)
        && rxOps.get(3).contains(PartyModels.OP_S2C_MEMBER_CHANGE_VILLAGE), "sync ops received");
    check(events.contains("wave:2") && events.contains("done"), "listener events fired");

    PacketWriter leadW = new PacketWriter();
    PartyModels.writeWString(leadW, "Bob");
    sendParty(parties, seen, leader, PartyModels.OP_C2S_CHANGE_LEADER, leadW);
    check(parties.getPartyInfo(partySerial).leaderCharId() == 2, "leader transferred to Bob");

    PacketWriter kickW = new PacketWriter();
    PartyModels.writeWString(kickW, "Carol");
    sendParty(parties, seen, member, PartyModels.OP_C2S_KICK, kickW);
    check(parties.getMyPartyInfo(3) == null, "Carol kicked");

    sendParty(parties, seen, leader, PartyModels.OP_C2S_LEAVE, new PacketWriter());
    check(parties.getMyPartyInfo(1) == null && parties.memberIdsOf(2).equals(Set.of(2)), "Alice left");
    check(parties.disbandParty(member).status() == PartyModels.Status.OK
        && parties.getPartyInfo(partySerial) == null, "Bob disbanded");
    check(guest.characterId() == 4, "unused peer ok");
  }

  private record WaitingFixture(
      PartyRuntimeService parties,
      Map<Integer, List<Integer>> rxOps,
      Session alice,
      Session bob,
      Session carol,
      int partySerial) {}

  private static WaitingFixture makeThreeMemberParty() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    PartyRuntimeService parties =
        new PartyRuntimeService(sessions, new RoomInviteLobbyService(), st -> true, (peer, pkt) ->
            rxOps.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt.opcode()));
    Session alice = makeSession(sessions, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 2, "Bob", "TownA", "S1", 5f, 0f);
    Session carol = makeSession(sessions, 3, "Carol", "TownA", "S1", 8f, 0f);
    var created = parties.createParty(alice, "WaitRun", "TownA", 101, "TownA", 2, 4, "", true);
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);
    parties.invite(alice, "Carol");
    parties.respondInvite(carol, 0);
    rxOps.values().forEach(List::clear);
    return new WaitingFixture(parties, rxOps, alice, bob, carol, created.party().partySerial());
  }

  private static void checkWaitingReset(PartyRuntimeService parties, int partySerial, String label) {
    var snap = parties.getPartyInfo(partySerial);
    check(snap != null && !snap.enterWaiting(), label + ": enterWaiting reset to false");
    check(snap.members().stream().noneMatch(PartyModels.MemberSnapshot::ready),
        label + ": all member ready flags reset to false");
  }

  private static void testEnterWaitingStateMachine() {
    testAsyncReadyCompletesEnterWaiting();
    testKickUnreadyCompletesEnterWaiting();
    testLeaveUnreadyCompletesEnterWaiting();
    testActiveRunGuardsRestartUntilCompleted();
  }

  private static void testAsyncReadyCompletesEnterWaiting() {
    var f = makeThreeMemberParty();
    f.parties().setReady(f.alice(), true);
    f.parties().setReady(f.bob(), true);
    var waitRes = f.parties().startEnterWaiting(f.alice(), 2);
    check(waitRes.status() == PartyModels.Status.NOT_READY, "async start returns NOT_READY");
    check(f.parties().getPartyInfo(f.partySerial()).enterWaiting(), "enterWaiting stays true");
    check(f.parties().dungeonSync().snapshot(f.partySerial()) == null, "no run before all ready");
    check(!f.rxOps().get(1).contains(PartyModels.OP_S2C_COMPLETE_ENTER_WAITING),
        "no 0xD68F before Carol ready");

    check(f.parties().handle(f.carol(),
        new Packet(PartyModels.OP_C2S_CHANGE_ENTER_WAITING_STATE, new PacketWriter().u8(1).toByteArray())),
        "Carol 0x22E3 handled");
    for (int id : List.of(1, 2, 3)) {
      List<Integer> ops = f.rxOps().get(id);
      int readyIdx = ops.lastIndexOf(PartyModels.OP_S2C_CHANGE_ENTER_WAITING_STATE);
      int completeIdx = ops.lastIndexOf(PartyModels.OP_S2C_COMPLETE_ENTER_WAITING);
      check(readyIdx >= 0 && completeIdx > readyIdx, "member " + id + " got 0x6C94 then 0xD68F");
    }
    var run = f.parties().dungeonSync().snapshot(f.partySerial());
    check(run != null && run.parallelMazeStep() == 2, "dungeon run created with step=2");
    checkWaitingReset(f.parties(), f.partySerial(), "async ready");
  }

  private static void testKickUnreadyCompletesEnterWaiting() {
    var f = makeThreeMemberParty();
    f.parties().setReady(f.alice(), true);
    f.parties().setReady(f.bob(), true);
    check(f.parties().startEnterWaiting(f.alice(), 3).status() == PartyModels.Status.NOT_READY,
        "kick case waiting");
    f.rxOps().values().forEach(List::clear);

    PacketWriter kickW = new PacketWriter();
    PartyModels.writeWString(kickW, "Carol");
    check(f.parties().handle(f.alice(), new Packet(PartyModels.OP_C2S_KICK, kickW.toByteArray())),
        "kick 0x8674 handled");
    for (int id : List.of(1, 2)) {
      List<Integer> ops = f.rxOps().get(id);
      int leaveIdx = ops.indexOf(PartyModels.OP_S2C_LEAVE);
      int completeIdx = ops.indexOf(PartyModels.OP_S2C_COMPLETE_ENTER_WAITING);
      check(leaveIdx >= 0 && completeIdx > leaveIdx, "kick: member " + id + " got 0xA060 then 0xD68F");
    }
    check(!f.rxOps().get(3).contains(PartyModels.OP_S2C_COMPLETE_ENTER_WAITING),
        "kicked Carol did not receive 0xD68F");
    check(f.parties().dungeonSync().snapshot(f.partySerial()) != null, "kick launched dungeon run");
    checkWaitingReset(f.parties(), f.partySerial(), "kick");
  }

  private static void testLeaveUnreadyCompletesEnterWaiting() {
    var f = makeThreeMemberParty();
    f.parties().setReady(f.alice(), true);
    f.parties().setReady(f.bob(), true);
    check(f.parties().startEnterWaiting(f.alice(), 4).status() == PartyModels.Status.NOT_READY,
        "leave case waiting");
    f.rxOps().values().forEach(List::clear);

    check(f.parties().handle(f.carol(), new Packet(PartyModels.OP_C2S_LEAVE, new byte[0])),
        "leave 0xF0B6 handled");
    for (int id : List.of(1, 2)) {
      List<Integer> ops = f.rxOps().get(id);
      int leaveIdx = ops.indexOf(PartyModels.OP_S2C_LEAVE);
      int completeIdx = ops.indexOf(PartyModels.OP_S2C_COMPLETE_ENTER_WAITING);
      check(leaveIdx >= 0 && completeIdx > leaveIdx, "leave: member " + id + " got 0xA060 then 0xD68F");
    }
    check(!f.rxOps().get(3).contains(PartyModels.OP_S2C_COMPLETE_ENTER_WAITING),
        "departed Carol did not receive 0xD68F");
    check(f.parties().dungeonSync().snapshot(f.partySerial()) != null, "leave launched dungeon run");
    checkWaitingReset(f.parties(), f.partySerial(), "leave");
  }

  private static void testActiveRunGuardsRestartUntilCompleted() {
    var f = makeThreeMemberParty();
    f.parties().setReady(f.alice(), true);
    f.parties().setReady(f.bob(), true);
    f.parties().setReady(f.carol(), true);
    check(f.parties().startEnterWaiting(f.alice(), 1).status() == PartyModels.Status.OK,
        "initial sync launch ok");
    PartyDungeonSync ds = f.parties().dungeonSync();
    var wave2 = ds.advanceWave(f.partySerial(), 2, Map.of(9001, 500L));
    check(wave2 != null && wave2.waveIndex() == 2, "wave 2 active");
    String firstRunId = wave2.runId();

    f.parties().setReady(f.alice(), true);
    f.parties().setReady(f.bob(), true);
    f.parties().setReady(f.carol(), true);
    f.rxOps().values().forEach(List::clear);
    var dup = f.parties().startEnterWaiting(f.alice(), 1);
    check(dup.status() == PartyModels.Status.INVALID_STATE && dup.code() == 9,
        "active run rejects duplicate startEnterWaiting with INVALID_STATE");
    check(f.rxOps().values().stream().allMatch(List::isEmpty),
        "rejected startEnterWaiting broadcasts nothing");
    var stillActive = ds.snapshot(f.partySerial());
    check(stillActive != null && firstRunId.equals(stillActive.runId())
        && stillActive.waveIndex() == 2, "active runId and waveIndex preserved");

    check(ds.completeRun(f.partySerial()).completed(), "completeRun marks completed");
    var restart = f.parties().startEnterWaiting(f.alice(), 2);
    check(restart.status() == PartyModels.Status.OK, "restart allowed after completeRun");
    var secondRun = ds.snapshot(f.partySerial());
    check(secondRun != null && !firstRunId.equals(secondRun.runId())
        && secondRun.waveIndex() == 1, "new runId created after completion");
    checkWaitingReset(f.parties(), f.partySerial(), "post-complete restart");
  }

  private static void testPartyDungeonLifecycleClosure() {
    testEnterWaitingTimeoutAutoRollbackAndLazyRecovery();
    testVillageReturnAndCompleteByCharReleaseRunLock();
    testStaleRunWatchdogPreventsDeadlock();
    testRuntimeSyncFacadeMethodsAndListenerHooks();
  }

  private static void testEnterWaitingTimeoutAutoRollbackAndLazyRecovery() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(10_000_000_000L);
    PartyRuntimeService parties = makePartyServiceWithClock(
        sessions,
        (peer, pkt) -> rxOps.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt.opcode()),
        clockNs::get);
    Session alice = makeSession(sessions, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 2, "Bob", "TownA", "S1", 5f, 0f);
    Session carol = makeSession(sessions, 3, "Carol", "TownA", "S1", 8f, 0f);
    int partySerial = parties.createParty(alice, "TimeoutRun", "TownA", 101, "TownA", 2, 4, "", true)
        .party().partySerial();
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);
    parties.invite(alice, "Carol");
    parties.respondInvite(carol, 0);
    rxOps.values().forEach(List::clear);

    parties.setReady(alice, true);
    parties.setReady(bob, true);
    check(parties.startEnterWaiting(alice, 1).status() == PartyModels.Status.NOT_READY,
        "timeout case enters waiting with 2/3 ready");

    clockNs.addAndGet(PartyModels.ENTER_WAITING_TTL_NS - 1L);
    check(parties.tickMaintenance() == 0, "before TTL tickMaintenance does not cancel waiting");
    check(parties.getPartyInfo(partySerial).enterWaiting(), "waiting still active before TTL");
    check(cancelWaitingNotices(rxOps, 1) == 0, "no 0x79B2 before TTL");

    clockNs.addAndGet(2L);
    check(parties.tickMaintenance() == 1, "after TTL tickMaintenance reconciles 1 party");
    checkWaitingReset(parties, partySerial, "enter waiting timeout");
    for (int id : List.of(1, 2, 3)) {
      check(cancelWaitingNotices(rxOps, id) == 1, "member " + id + " received 0x79B2 on timeout");
    }

    rxOps.values().forEach(List::clear);
    parties.setReady(alice, true);
    parties.setReady(bob, true);
    parties.setReady(carol, true);
    check(parties.startEnterWaiting(alice, 2).status() == PartyModels.Status.OK,
        "party can immediately re-launch after waiting timeout");
    check(rxOps.get(3).contains(PartyModels.OP_S2C_COMPLETE_ENTER_WAITING), "0xD68F sent after recovery");
    check(parties.completePartyRun(partySerial).completed(), "completePartyRun releases run");

    // Lazy timeout triggered by setReady without calling tickMaintenance
    rxOps.values().forEach(List::clear);
    parties.setReady(alice, true);
    parties.setReady(bob, true);
    check(parties.startEnterWaiting(alice, 3).status() == PartyModels.Status.NOT_READY,
        "second waiting started for lazy timeout");
    rxOps.values().forEach(List::clear);
    clockNs.addAndGet(PartyModels.ENTER_WAITING_TTL_NS + 1L);
    check(parties.setReady(carol, true).status() == PartyModels.Status.OK,
        "lazy setReady succeeds after waiting timeout");
    var afterLazy = parties.getPartyInfo(partySerial);
    check(!afterLazy.enterWaiting() && !memberReady(afterLazy, 1) && !memberReady(afterLazy, 2)
        && memberReady(afterLazy, 3), "lazy timeout cleared waiting and previous ready flags");
    for (int id : List.of(1, 2, 3)) {
      List<Integer> ops = rxOps.get(id);
      int cancelIdx = ops.indexOf(PartyModels.OP_S2C_CANCEL_ENTER_WAITING);
      int readyIdx = ops.lastIndexOf(PartyModels.OP_S2C_CHANGE_ENTER_WAITING_STATE);
      check(cancelIdx >= 0 && readyIdx > cancelIdx,
          "lazy timeout sent 0x79B2 before 0x6C94 for member " + id);
      check(!ops.contains(PartyModels.OP_S2C_COMPLETE_ENTER_WAITING),
          "lazy timeout did not launch expired waiting");
    }
  }

  private static void testVillageReturnAndCompleteByCharReleaseRunLock() {
    var f = makeThreeMemberParty();
    List<String> events = new ArrayList<>();
    f.parties().setDungeonEventListener(new PartyDungeonSync.DungeonEventListener() {
      @Override public void onRunStarted(PartyDungeonSync.RunSnapshot run) {
        events.add("start:" + run.runId());
      }
      @Override public void onRunCompleted(PartyDungeonSync.RunSnapshot run) {
        events.add("complete:" + run.runId());
      }
    });
    f.parties().setReady(f.alice(), true);
    f.parties().setReady(f.bob(), true);
    f.parties().setReady(f.carol(), true);
    check(f.parties().startEnterWaiting(f.alice(), 1).status() == PartyModels.Status.OK,
        "first run launched");
    PartyDungeonSync ds = f.parties().dungeonSync();
    String firstRunId = ds.snapshot(f.partySerial()).runId();
    check(ds.hasActiveRun(f.partySerial()), "first run active");

    var blockedRestart = f.parties().startEnterWaiting(f.alice(), 2);
    check(blockedRestart.status() == PartyModels.Status.INVALID_STATE
        && "RUN_IN_PROGRESS".equals(blockedRestart.message()),
        "active run blocks startEnterWaiting with RUN_IN_PROGRESS");

    f.parties().notifyMemberStageChanged(f.alice(), "TownA", true);
    check(ds.hasActiveRun(f.partySerial()), "1/3 returned keeps run active");
    f.parties().notifyMemberStageChanged(f.bob(), "TownA", true);
    check(ds.hasActiveRun(f.partySerial()), "2/3 returned keeps run active");
    f.parties().notifyMemberStageChanged(f.carol(), "TownA", true);
    check(!ds.hasActiveRun(f.partySerial()), "3/3 returned releases RUN_IN_PROGRESS lock");
    check(events.stream().filter(e -> e.equals("complete:" + firstRunId)).count() == 1,
        "onRunCompleted fired once when last member returned to village");

    // Idempotent duplicate notifications
    f.parties().notifyMemberStageChanged(f.carol(), "TownA", true);
    f.parties().completePartyRunByChar(f.alice().characterId());
    check(events.stream().filter(e -> e.equals("complete:" + firstRunId)).count() == 1,
        "duplicate completion does not double-fire onRunCompleted");

    f.parties().setReady(f.alice(), true);
    f.parties().setReady(f.bob(), true);
    f.parties().setReady(f.carol(), true);
    check(f.parties().startEnterWaiting(f.alice(), 2).status() == PartyModels.Status.OK,
        "second run launched without disbanding party");
    String secondRunId = ds.snapshot(f.partySerial()).runId();
    check(!firstRunId.equals(secondRunId) && ds.hasActiveRun(f.partySerial()),
        "second run generated distinct runId");

    var done2 = f.parties().completePartyRunByChar(f.bob().characterId());
    check(done2 != null && done2.completed() && !ds.hasActiveRun(f.partySerial()),
        "completePartyRunByChar releases lock");
    check(events.stream().filter(e -> e.equals("complete:" + secondRunId)).count() == 1,
        "onRunCompleted fired once for second run");

    f.parties().setReady(f.alice(), true);
    f.parties().setReady(f.bob(), true);
    f.parties().setReady(f.carol(), true);
    check(f.parties().startEnterWaiting(f.alice(), 3).status() == PartyModels.Status.OK,
        "third run launched after completePartyRunByChar");
    String thirdRunId = ds.snapshot(f.partySerial()).runId();
    check(!secondRunId.equals(thirdRunId), "third run generated distinct runId");
    check(ds.completeRunByRunId(thirdRunId).completed() && !ds.hasActiveRun(f.partySerial()),
        "completeRunByRunId releases lock");
    check(ds.completeRunByRunId(thirdRunId).completed(), "completeRunByRunId is idempotent");
    check(events.stream().filter(e -> e.equals("complete:" + thirdRunId)).count() == 1,
        "onRunCompleted fired once for third run");
  }

  private static void testStaleRunWatchdogPreventsDeadlock() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(20_000_000_000L);
    PartyRuntimeService parties = makePartyServiceWithClock(
        sessions,
        (peer, pkt) -> rxOps.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt.opcode()),
        clockNs::get);
    List<String> aborted = new ArrayList<>();
    parties.setDungeonEventListener(new PartyDungeonSync.DungeonEventListener() {
      @Override public void onRunAborted(PartyDungeonSync.RunSnapshot run, String reason) {
        aborted.add(run.runId() + ":" + reason);
      }
    });
    Session alice = makeSession(sessions, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 2, "Bob", "TownA", "S1", 5f, 0f);
    int partySerial = parties.createParty(alice, "StaleRun", "TownA", 101, "TownA", 1, 4, "", true)
        .party().partySerial();
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);

    parties.setReady(alice, true);
    parties.setReady(bob, true);
    check(parties.startEnterWaiting(alice, 1).status() == PartyModels.Status.OK, "stale test run launched");
    String firstRunId = parties.dungeonSync().snapshot(partySerial).runId();
    alice.villageEntry(false);
    alice.currentStage("DungeonA");
    bob.villageEntry(false);
    bob.currentStage("DungeonA");

    clockNs.addAndGet(PartyModels.RUN_MAX_IDLE_TTL_NS - 1L);
    check(parties.startEnterWaiting(alice, 2).status() == PartyModels.Status.INVALID_STATE,
        "before max idle TTL run stays active");

    clockNs.addAndGet(2L);
    parties.setReady(alice, true);
    parties.setReady(bob, true);
    check(parties.startEnterWaiting(alice, 2).status() == PartyModels.Status.OK,
        "past max idle TTL stale run auto-aborted and new run launched");
    check(aborted.equals(List.of(firstRunId + ":STALE_IDLE_TIMEOUT")),
        "onRunAborted fired with STALE_IDLE_TIMEOUT");
    check(!firstRunId.equals(parties.dungeonSync().snapshot(partySerial).runId()),
        "new runId created after stale run abort");
  }

  private static void testRuntimeSyncFacadeMethodsAndListenerHooks() {
    var f = makeThreeMemberParty();
    List<String> events = new ArrayList<>();
    f.parties().setDungeonEventListener(new PartyDungeonSync.DungeonEventListener() {
      @Override public void onMemberVitalsChanged(
          PartyDungeonSync.RunSnapshot run, PartyDungeonSync.MemberVitals vitals) {
        events.add("vitals:" + vitals.characterId() + ":" + vitals.hp() + "/" + vitals.mp());
      }
      @Override public void onDropAssigned(
          PartyDungeonSync.RunSnapshot run, PartyDungeonSync.DropAssignment drop) {
        events.add("drop:" + drop.ownerCharId() + ":" + drop.rule());
      }
      @Override public void onRunAborted(PartyDungeonSync.RunSnapshot run, String reason) {
        events.add("abort:" + reason);
      }
    });
    f.rxOps().values().forEach(List::clear);
    var lootRes = f.parties().updateLootRule(f.alice(), LootRule.LEADER_MASTER);
    check(lootRes.status() == PartyModels.Status.OK
        && lootRes.party().lootRule() == LootRule.LEADER_MASTER,
        "updateLootRule updates party loot rule");
    check(f.rxOps().get(2).contains(PartyModels.OP_S2C_PARTY_INFO_RESULT),
        "updateLootRule broadcasts 0x901F");
    f.parties().setReady(f.alice(), true);
    f.parties().setReady(f.bob(), true);
    f.parties().setReady(f.carol(), true);
    check(f.parties().startEnterWaiting(f.alice(), 1).status() == PartyModels.Status.OK,
        "facade test run launched");
    f.rxOps().values().forEach(List::clear);

    var drop = f.parties().dungeonSync().assignDrop(f.partySerial(), "facade-drop-1", "Relic_A", 1, 2);
    check(drop != null && drop.ownerCharId() == 1 && drop.rule() == LootRule.LEADER_MASTER,
        "loot rule synced into active dungeon run");

    var synced = f.parties().syncMemberState(f.bob(), 640L, 1200L, 180, 400, 35, 4);
    var bobSnap = findMemberSnap(synced, 2);
    check(bobSnap.hp() == 640L && bobSnap.maxHp() == 1200L && bobSnap.mp() == 180
        && bobSnap.level() == 35 && bobSnap.classType() == 4,
        "syncMemberState updates party snapshot");
    check(events.contains("vitals:2:640/180") && events.contains("drop:1:LEADER_MASTER"),
        "syncMemberState and assignDrop triggered listener callbacks");

    check(f.parties().broadcastMemberMove(f.alice(), 10.5f, 1.0f, -3.5f) == 2,
        "broadcastMemberMove delivers to 2 peers");
    check(f.rxOps().get(2).contains(PartyModels.OP_S2C_MEMBER_SYNC_POSITION)
        && f.rxOps().get(3).contains(PartyModels.OP_S2C_MEMBER_SYNC_POSITION),
        "broadcastMemberMove sent 0x05C5 to peers");

    check(f.parties().broadcastMemberVillageChange(f.alice(), "TownB") == 2,
        "broadcastMemberVillageChange delivers to 2 peers");
    check("TownB".equals(findMemberSnap(f.parties().getPartyInfo(f.partySerial()), 1).villageId()),
        "broadcastMemberVillageChange updated member villageId");
    check(f.rxOps().get(2).contains(PartyModels.OP_S2C_MEMBER_CHANGE_VILLAGE)
        && f.rxOps().get(3).contains(PartyModels.OP_S2C_MEMBER_CHANGE_VILLAGE),
        "broadcastMemberVillageChange sent 0x56A4 to peers");

    check(f.parties().disbandParty(f.alice()).status() == PartyModels.Status.OK, "disbandParty ok");
    check(events.contains("abort:PARTY_DISBANDED"), "disbandParty fired onRunAborted");
  }

  private static int warpGateNotices(Map<Integer, List<Integer>> rxOps, int charId) {
    return java.util.Collections.frequency(
        rxOps.getOrDefault(charId, List.of()), PartyModels.OP_S2C_STEP_IN_WARP_GATE);
  }

  private static PartyModels.MemberSnapshot findMemberSnap(
      PartyModels.PartySnapshot snap, int charId) {
    return snap.members().stream()
        .filter(m -> m.characterId() == charId)
        .findFirst()
        .orElseThrow();
  }

  private static void testPartyWarpGateValidationAndConcurrency() throws Exception {
    testPartyWarpGateStageAndPayloadGuards();
    testPartyWarpGateStepOutIdempotency();
    testPartyWarpGateEmptyStageFallbackAndHook();
    testPartyWarpGateConcurrentLeaveAndKick();
  }

  private static void testPartyWarpGateStageAndPayloadGuards() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    PartyRuntimeService parties =
        new PartyRuntimeService(sessions, new RoomInviteLobbyService(), st -> true, (peer, pkt) ->
            rxOps.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt.opcode()));
    Session alice = makeSession(sessions, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 2, "Bob", "TownB", "S1", 5f, 0f);
    var created = parties.createParty(alice, "WarpRun", "TownA", 101, "TownA", 1, 4, "", false);
    int partySerial = created.party().partySerial();
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);
    rxOps.values().forEach(List::clear);

    var remoteRes = parties.stepInWarpGate(bob, true, "GATE_1");
    check(remoteRes.status() == PartyModels.Status.INVALID_STATE && remoteRes.code() == 9
        && "STAGE_MISMATCH".equals(remoteRes.message()),
        "remote town member rejected with STAGE_MISMATCH, got " + remoteRes);
    check(warpGateNotices(rxOps, 1) == 0 && !findMemberSnap(parties.getPartyInfo(partySerial), 2).inWarpGate(),
        "remote step-in did not broadcast 0x7B67 or mutate state");

    bob.currentStage("   ");
    var blankStageRes = parties.stepInWarpGate(bob, true, "GATE_1");
    check(blankStageRes.status() == PartyModels.Status.INVALID_STATE && blankStageRes.code() == 9,
        "blank stage member rejected");
    check(warpGateNotices(rxOps, 1) == 0, "blank stage did not broadcast 0x7B67");

    bob.currentStage("TownA");
    String forged2060 = "G".repeat(2060);
    var oversizedRes = parties.stepInWarpGate(bob, true, forged2060);
    check(oversizedRes.status() == PartyModels.Status.INVALID_STATE && oversizedRes.code() == 9,
        "2060-char forged warpGateId rejected");
    PacketWriter forgedWire = new PacketWriter().u8(1);
    PartyModels.writeWString(forgedWire, forged2060);
    check(parties.handle(bob, new Packet(PartyModels.OP_C2S_STEP_IN_WARP_GATE, forgedWire.toByteArray())),
        "forged 0xEA01 wire packet handled safely");
    for (String badGate : List.of("", "   ", "GATE_1\n", "GATE\t1", "GATE\u00001", "A".repeat(65))) {
      var badRes = parties.stepInWarpGate(bob, true, badGate);
      check(badRes.status() == PartyModels.Status.INVALID_STATE && badRes.code() == 9,
          "malformed warpGateId rejected: " + badGate.length());
    }
    check(warpGateNotices(rxOps, 1) == 0, "malformed/oversized payloads never broadcast 0x7B67");
  }

  private static void testPartyWarpGateStepOutIdempotency() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    PartyRuntimeService parties =
        new PartyRuntimeService(sessions, new RoomInviteLobbyService(), st -> true, (peer, pkt) ->
            rxOps.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt.opcode()));
    Session alice = makeSession(sessions, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 2, "Bob", "TownA", "S1", 5f, 0f);
    var created = parties.createParty(alice, "WarpOut", "TownA", 101, "TownA", 1, 4, "", false);
    int partySerial = created.party().partySerial();
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);
    rxOps.values().forEach(List::clear);

    var validIn = parties.stepInWarpGate(bob, true, "StageStartWarpGate_01");
    check(validIn.status() == PartyModels.Status.OK && warpGateNotices(rxOps, 1) == 1,
        "same-stage valid step-in broadcasts 0x7B67");
    var bobIn = findMemberSnap(parties.getPartyInfo(partySerial), 2);
    check(bobIn.inWarpGate() && "StageStartWarpGate_01".equals(bobIn.warpGateId())
        && "TownA".equals(bobIn.villageId()), "member warp state and villageId updated");

    var wrongOut = parties.stepInWarpGate(bob, false, "OTHER_GATE");
    check(wrongOut.status() == PartyModels.Status.INVALID_STATE && warpGateNotices(rxOps, 1) == 1,
        "mismatched gate step-out rejected without broadcast");

    var validOut = parties.stepInWarpGate(bob, false, "StageStartWarpGate_01");
    check(validOut.status() == PartyModels.Status.OK && warpGateNotices(rxOps, 1) == 2,
        "matching gate step-out broadcasts 0x7B67 once");
    check(!findMemberSnap(parties.getPartyInfo(partySerial), 2).inWarpGate(), "member exited warp gate");

    var dupOutEmpty = parties.stepInWarpGate(bob, false, "");
    var dupOutSame = parties.stepInWarpGate(bob, false, "StageStartWarpGate_01");
    check(dupOutEmpty.status() == PartyModels.Status.OK && dupOutSame.status() == PartyModels.Status.OK
        && warpGateNotices(rxOps, 1) == 2,
        "duplicate step-out is idempotent without extra 0x7B67 broadcast");

    String maxLenGate = "W".repeat(PartyModels.MAX_WARP_GATE_ID_LENGTH);
    check(parties.stepInWarpGate(bob, true, maxLenGate).status() == PartyModels.Status.OK
        && warpGateNotices(rxOps, 1) == 3, "64-char boundary warpGateId accepted");
    check(parties.stepInWarpGate(bob, false, "").status() == PartyModels.Status.OK
        && warpGateNotices(rxOps, 1) == 4, "empty-string step-out accepted and broadcast");
  }

  private static void testPartyWarpGateEmptyStageFallbackAndHook() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    PartyRuntimeService parties =
        new PartyRuntimeService(
            sessions,
            new RoomInviteLobbyService(),
            st -> true,
            (peer, pkt) -> rxOps.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt.opcode()),
            (sess, gate) -> "ALLOWED_GATE".equals(gate));
    Session alice = makeSession(sessions, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 2, "Bob", "TownB", "S1", 5f, 0f);
    parties.createParty(alice, "EmptyStage", "TownA", 101, "", 1, 4, "", false);
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);
    rxOps.values().forEach(List::clear);

    var mismatch = parties.stepInWarpGate(bob, true, "ALLOWED_GATE");
    check(mismatch.status() == PartyModels.Status.INVALID_STATE
        && "STAGE_MISMATCH".equals(mismatch.message()),
        "empty party stageId still enforces online leader live stage");

    bob.currentStage("TownA");
    var hookBlocked = parties.stepInWarpGate(bob, true, "GATE_1");
    check(hookBlocked.status() == PartyModels.Status.INVALID_STATE && warpGateNotices(rxOps, 1) == 0,
        "custom warpGateValidator hook blocks disallowed gate");
    var hookAllowed = parties.stepInWarpGate(bob, true, "ALLOWED_GATE");
    check(hookAllowed.status() == PartyModels.Status.OK && warpGateNotices(rxOps, 1) == 1,
        "custom warpGateValidator hook allows valid gate");
  }

  private static void testPartyWarpGateConcurrentLeaveAndKick() throws Exception {
    for (int round = 0; round < 50; round++) {
      SessionManager sessions = new SessionManager();
      Map<Integer, List<Integer>> rxOps = new ConcurrentHashMap<>();
      PartyRuntimeService parties =
          new PartyRuntimeService(sessions, new RoomInviteLobbyService(), st -> true, (peer, pkt) ->
              rxOps.computeIfAbsent(peer.characterId(),
                  k -> java.util.Collections.synchronizedList(new ArrayList<>())).add(pkt.opcode()));
      Session alice = makeSession(sessions, 1, "Alice", "TownA", "S1", 0f, 0f);
      Session bob = makeSession(sessions, 2, "Bob", "TownA", "S1", 5f, 0f);
      parties.createParty(alice, "ConcRun" + round, "TownA", 101, "TownA", 1, 4, "", false);
      parties.invite(alice, "Bob");
      parties.respondInvite(bob, 0);

      CountDownLatch start = new CountDownLatch(1);
      AtomicReference<Throwable> err = new AtomicReference<>();
      boolean useLeave = (round % 2 == 0);
      Thread tWarp = new Thread(() -> {
        try {
          start.await();
          parties.stepInWarpGate(bob, true, "GATE_1");
        } catch (Throwable ex) {
          err.compareAndSet(null, ex);
        }
      });
      Thread tExit = new Thread(() -> {
        try {
          start.await();
          if (useLeave) {
            parties.leave(bob);
          } else {
            parties.kick(alice, "Bob");
          }
        } catch (Throwable ex) {
          err.compareAndSet(null, ex);
        }
      });
      tWarp.start();
      tExit.start();
      start.countDown();
      tWarp.join();
      tExit.join();

      check(err.get() == null, "concurrency round " + round + " threw: " + err.get());
      check(parties.getMyPartyInfo(2) == null, "round " + round + " Bob removed from party");
      rxOps.values().forEach(List::clear);
      var afterExit = parties.stepInWarpGate(bob, true, "GATE_1");
      check(afterExit.status() == PartyModels.Status.NOT_IN_PARTY
          && warpGateNotices(rxOps, 1) == 0,
          "round " + round + " departed Bob cannot broadcast 0x7B67 to original party");
    }
  }

  private static PartyRuntimeService makePartyServiceWithClock(
      SessionManager sessions, BiConsumer<Session, Packet> sink, LongSupplier clockNs) {
    try {
      Constructor<PartyRuntimeService> ctor = PartyRuntimeService.class.getDeclaredConstructor(
          SessionManager.class, RoomInviteLobbyService.class, Predicate.class,
          BiConsumer.class, LongSupplier.class);
      ctor.setAccessible(true);
      return ctor.newInstance(
          sessions, new RoomInviteLobbyService(), (Predicate<String>) st -> true, sink, clockNs);
    } catch (Exception ex) {
      throw new AssertionError("Failed to construct PartyRuntimeService with test clock", ex);
    }
  }

  private static List<Integer> decodeAcceptResults(List<Packet> packets) {
    List<Integer> codes = new ArrayList<>();
    for (Packet pkt : packets) {
      if (pkt.opcode() == PartyModels.OP_S2C_ACCEPT) {
        codes.add((int) new PacketReader(pkt.body()).u32());
      }
    }
    return codes;
  }

  private static void testPartyInviteLifecycleTtlAndGating() {
    testKickedMemberCannotRejoinViaStaleInvite();
    testFormerLeaderInviteInvalidatedOnTransferAndLeave();
    testThirdPartyInviteBlockedWhileActiveAllowedAfterExpiryOrDisband();
    testFullPartyInviteResponseEmitsNonZeroAcceptCode();
    testInviteAndJoinRequestTtlExpiry();
    testConcurrentInviteAcceptAndJoinRace50Rounds();
  }

  private static void testKickedMemberCannotRejoinViaStaleInvite() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rxPkts = new HashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(
        sessions, new RoomInviteLobbyService(), st -> true,
        (peer, pkt) -> rxPkts.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt));
    Session alice = makeSession(sessions, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 102, "Bob", "TownA", "S1", 5f, 0f);
    check(parties.createParty(alice, "Sec12A", "TownA", 101, "Stage1", 1, 4, "pw1", true).status()
        == PartyModels.Status.OK, "scenarioA create party");
    check(parties.invite(alice, "Bob").status() == PartyModels.Status.OK, "scenarioA invite Bob");
    check(parties.requestJoinParty(bob, "Alice", "pw1").status() == PartyModels.Status.OK,
        "scenarioA Bob auto-joined via requestJoinParty");
    check(parties.kick(alice, "Bob").status() == PartyModels.Status.OK, "scenarioA Alice kicked Bob");
    rxPkts.values().forEach(List::clear);

    var directReplay = parties.respondInvite(bob, 0);
    check(directReplay.status() == PartyModels.Status.NO_PENDING_INVITE,
        "scenarioA direct replay must return NO_PENDING_INVITE, got " + directReplay.status());
    check(parties.getMyPartyInfo(102) == null, "scenarioA Bob stays outside party after direct replay");
    check(!decodeAcceptResults(rxPkts.getOrDefault(102, List.of())).contains(0),
        "scenarioA Bob must not receive OP_S2C_ACCEPT(0) on direct replay");

    check(parties.handle(bob, new Packet(PartyModels.OP_C2S_ACCEPT, new PacketWriter().u32(0).toByteArray())),
        "scenarioA wire OP_C2S_ACCEPT handled");
    check(parties.getMyPartyInfo(102) == null, "scenarioA Bob stays outside party after wire replay");
    check(!decodeAcceptResults(rxPkts.getOrDefault(102, List.of())).contains(0),
        "scenarioA Bob must not receive OP_S2C_ACCEPT(0) on wire replay");
  }

  private static void testFormerLeaderInviteInvalidatedOnTransferAndLeave() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rxPkts = new HashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(
        sessions, new RoomInviteLobbyService(), st -> true,
        (peer, pkt) -> rxPkts.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt));
    Session alice = makeSession(sessions, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 102, "Bob", "TownA", "S1", 5f, 0f);
    Session carol = makeSession(sessions, 103, "Carol", "TownA", "S1", 8f, 0f);
    check(parties.createParty(alice, "Sec12B", "TownA", 101, "Stage1", 1, 4, "", true).status()
        == PartyModels.Status.OK, "scenarioB create party");
    check(parties.requestJoinParty(bob, "Alice", "").status() == PartyModels.Status.OK, "scenarioB Bob joins");
    check(parties.invite(alice, "Carol").status() == PartyModels.Status.OK, "scenarioB Alice invites Carol");
    check(parties.transferLeader(alice, "Bob").status() == PartyModels.Status.OK, "scenarioB transfer to Bob");
    rxPkts.values().forEach(List::clear);

    var afterTransfer = parties.respondInvite(carol, 0);
    check(afterTransfer.status() != PartyModels.Status.OK && parties.getMyPartyInfo(103) == null,
        "scenarioB Carol rejected after leader transfer, got " + afterTransfer.status());
    check(!decodeAcceptResults(rxPkts.getOrDefault(103, List.of())).contains(0),
        "scenarioB Carol must not receive OP_S2C_ACCEPT(0) after transfer");

    check(parties.invite(bob, "Carol").status() == PartyModels.Status.OK, "scenarioB Bob invites Carol");
    check(parties.leave(bob).status() == PartyModels.Status.OK, "scenarioB Bob leaves, Alice becomes leader");
    rxPkts.values().forEach(List::clear);

    var afterLeave = parties.respondInvite(carol, 0);
    check(afterLeave.status() != PartyModels.Status.OK && parties.getMyPartyInfo(103) == null,
        "scenarioB Carol rejected after leader leave, got " + afterLeave.status());
    check(!decodeAcceptResults(rxPkts.getOrDefault(103, List.of())).contains(0),
        "scenarioB Carol must not receive OP_S2C_ACCEPT(0) after leader leave");
  }

  private static void testThirdPartyInviteBlockedWhileActiveAllowedAfterExpiryOrDisband() {
    SessionManager sessions = new SessionManager();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    PartyRuntimeService parties = makePartyServiceWithClock(sessions, (peer, pkt) -> {}, clockNs::get);
    Session alice = makeSession(sessions, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session carol = makeSession(sessions, 103, "Carol", "TownA", "S1", 8f, 0f);
    Session dave = makeSession(sessions, 104, "Dave", "TownA", "S1", 12f, 0f);
    var pAlice = parties.createParty(alice, "PartyA", "TownA", 101, "Stage1", 1, 4, "", false);
    var pDave = parties.createParty(dave, "PartyB", "TownA", 101, "Stage1", 1, 4, "", false);
    check(parties.invite(alice, "Carol").status() == PartyModels.Status.OK, "scenarioC Alice invites Carol");

    var hijack = parties.invite(dave, "Carol");
    check(hijack.status() == PartyModels.Status.INVALID_STATE,
        "scenarioC Dave invite must fail with INVALID_STATE, got " + hijack.status());
    check(parties.respondInvite(carol, 0).status() == PartyModels.Status.OK, "scenarioC Carol accepts Alice");
    check(parties.getMyPartyInfo(103).partySerial() == pAlice.party().partySerial(),
        "scenarioC Carol joined Alice party, not Dave");

    check(parties.leave(carol).status() == PartyModels.Status.OK, "scenarioC Carol leaves Alice");
    check(parties.invite(alice, "Carol").status() == PartyModels.Status.OK, "scenarioC Alice re-invites Carol");
    clockNs.addAndGet(PartyModels.INVITE_TTL_NS + 1L);
    check(parties.invite(dave, "Carol").status() == PartyModels.Status.OK,
        "scenarioC Dave can invite Carol after Alice invite expires");
    check(parties.disbandParty(dave).status() == PartyModels.Status.OK, "scenarioC Dave disbands");
    check(parties.respondInvite(carol, 0).status() == PartyModels.Status.NO_PENDING_INVITE,
        "scenarioC disbanded party invite cleared");
    check(pDave.party().partySerial() != pAlice.party().partySerial(), "scenarioC distinct party serials");
  }

  private static void testFullPartyInviteResponseEmitsNonZeroAcceptCode() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rxPkts = new HashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(
        sessions, new RoomInviteLobbyService(), st -> true,
        (peer, pkt) -> rxPkts.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt));
    Session alice = makeSession(sessions, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 102, "Bob", "TownA", "S1", 5f, 0f);
    Session carol = makeSession(sessions, 103, "Carol", "TownA", "S1", 8f, 0f);
    check(parties.createParty(alice, "Sec12D", "TownA", 101, "Stage1", 1, 2, "", true).status()
        == PartyModels.Status.OK, "scenarioD create 2-member party");
    check(parties.invite(alice, "Carol").status() == PartyModels.Status.OK, "scenarioD invite Carol");
    check(parties.requestJoinParty(bob, "Alice", "").status() == PartyModels.Status.OK,
        "scenarioD Bob fills last slot");
    rxPkts.values().forEach(List::clear);

    var fullRes = parties.respondInvite(carol, 0);
    check(fullRes.status() == PartyModels.Status.PARTY_FULL && fullRes.code() == 4,
        "scenarioD Carol full response returns PARTY_FULL(4), got " + fullRes);
    List<Packet> carolPkts = rxPkts.getOrDefault(103, List.of());
    List<Integer> acceptCodes = decodeAcceptResults(carolPkts);
    check(acceptCodes.equals(List.of(4)),
        "scenarioD Carol must receive OP_S2C_ACCEPT(4) only, got " + acceptCodes);
    check(carolPkts.stream().noneMatch(p -> p.opcode() == PartyModels.OP_S2C_ADD),
        "scenarioD Carol must not receive OP_S2C_ADD");
    check(carolPkts.stream().noneMatch(p -> p.opcode() == PartyModels.OP_S2C_PARTY_INFO_RESULT),
        "scenarioD Carol must not receive OP_S2C_PARTY_INFO_RESULT");
    check(parties.getMyPartyInfo(103) == null && parties.memberIdsOf(101).equals(Set.of(101, 102)),
        "scenarioD party membership unchanged");
  }

  private static void testInviteAndJoinRequestTtlExpiry() {
    SessionManager sessions = new SessionManager();
    AtomicLong clockNs = new AtomicLong(5_000_000_000L);
    Map<Integer, List<Packet>> rxPkts = new HashMap<>();
    PartyRuntimeService parties = makePartyServiceWithClock(
        sessions,
        (peer, pkt) -> rxPkts.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        clockNs::get);
    Session alice = makeSession(sessions, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 102, "Bob", "TownA", "S1", 5f, 0f);
    Session carol = makeSession(sessions, 103, "Carol", "TownA", "S1", 8f, 0f);
    check(parties.createParty(alice, "Sec12E", "TownA", 101, "Stage1", 1, 4, "", false).status()
        == PartyModels.Status.OK, "scenarioE create party");
    check(parties.invite(alice, "Carol").status() == PartyModels.Status.OK, "scenarioE invite Carol");
    check(parties.requestJoinParty(bob, "Alice", "").status() == PartyModels.Status.OK,
        "scenarioE Bob requests join");

    clockNs.addAndGet(Math.max(PartyModels.INVITE_TTL_NS, PartyModels.JOIN_REQUEST_TTL_NS) + 1L);
    rxPkts.values().forEach(List::clear);

    var expiredInvite = parties.respondInvite(carol, 0);
    check(expiredInvite.status() == PartyModels.Status.NO_PENDING_INVITE && expiredInvite.code() != 0,
        "scenarioE expired invite rejected, got " + expiredInvite);
    check(parties.getMyPartyInfo(103) == null, "scenarioE Carol not joined on expired invite");
    List<Integer> carolCodes = decodeAcceptResults(rxPkts.getOrDefault(103, List.of()));
    check(!carolCodes.isEmpty() && carolCodes.stream().allMatch(c -> c != 0),
        "scenarioE expired invite emits non-zero OP_S2C_ACCEPT, got " + carolCodes);

    var expiredJoin = parties.acceptJoinParty(alice, "Bob", true);
    check(expiredJoin.status() == PartyModels.Status.NO_PENDING_JOIN,
        "scenarioE expired join returns NO_PENDING_JOIN, got " + expiredJoin.status());
    check(parties.getMyPartyInfo(102) == null, "scenarioE Bob not joined on expired request");
  }

  private static void testConcurrentInviteAcceptAndJoinRace50Rounds() {
    for (int round = 0; round < 50; round++) {
      runConcurrentTwoInviteeRaceRound(round);
      runConcurrentInviteVsAcceptJoinRaceRound(round);
    }
  }

  private static void runConcurrentTwoInviteeRaceRound(int round) {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rxPkts = new ConcurrentHashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(
        sessions, new RoomInviteLobbyService(), st -> true,
        (peer, pkt) -> rxPkts.computeIfAbsent(peer.characterId(), k -> new CopyOnWriteArrayList<>()).add(pkt));
    Session alice = makeSession(sessions, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 102, "Bob", "TownA", "S1", 5f, 0f);
    Session carol = makeSession(sessions, 103, "Carol", "TownA", "S1", 8f, 0f);
    var created = parties.createParty(alice, "RaceInv-" + round, "TownA", 101, "Stage1", 1, 2, "", false);
    check(parties.invite(alice, "Bob").status() == PartyModels.Status.OK, "race invite Bob");
    check(parties.invite(alice, "Carol").status() == PartyModels.Status.OK, "race invite Carol");
    rxPkts.values().forEach(List::clear);

    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch go = new CountDownLatch(1);
    AtomicReference<PartyModels.ActionResult> rBob = new AtomicReference<>();
    AtomicReference<PartyModels.ActionResult> rCarol = new AtomicReference<>();
    Thread t1 = new Thread(() -> {
      ready.countDown();
      awaitLatch(go);
      rBob.set(parties.respondInvite(bob, 0));
    });
    Thread t2 = new Thread(() -> {
      ready.countDown();
      awaitLatch(go);
      rCarol.set(parties.respondInvite(carol, 0));
    });
    t1.start();
    t2.start();
    awaitLatch(ready);
    go.countDown();
    joinThread(t1);
    joinThread(t2);

    var snap = parties.getPartyInfo(created.party().partySerial());
    check(snap != null && snap.members().size() == 2,
        "race round " + round + " size must stay 2, got " + (snap == null ? -1 : snap.members().size()));
    boolean bobWon = rBob.get().status() == PartyModels.Status.OK;
    boolean carolWon = rCarol.get().status() == PartyModels.Status.OK;
    check(bobWon ^ carolWon, "race round " + round + " exactly one winner: bob=" + rBob.get()
        + " carol=" + rCarol.get());
    int winnerId = bobWon ? 102 : 103;
    int loserId = bobWon ? 103 : 102;
    PartyModels.ActionResult loserRes = bobWon ? rCarol.get() : rBob.get();
    check(loserRes.status() == PartyModels.Status.PARTY_FULL && loserRes.code() == 4,
        "race round " + round + " loser must get PARTY_FULL(4), got " + loserRes);
    check(decodeAcceptResults(rxPkts.getOrDefault(winnerId, List.of())).equals(List.of(0)),
        "race round " + round + " winner received OP_S2C_ACCEPT(0)");
    check(decodeAcceptResults(rxPkts.getOrDefault(loserId, List.of())).equals(List.of(4)),
        "race round " + round + " loser received OP_S2C_ACCEPT(4) only");
  }

  private static void runConcurrentInviteVsAcceptJoinRaceRound(int round) {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rxPkts = new ConcurrentHashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(
        sessions, new RoomInviteLobbyService(), st -> true,
        (peer, pkt) -> rxPkts.computeIfAbsent(peer.characterId(), k -> new CopyOnWriteArrayList<>()).add(pkt));
    Session alice = makeSession(sessions, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 102, "Bob", "TownA", "S1", 5f, 0f);
    Session carol = makeSession(sessions, 103, "Carol", "TownA", "S1", 8f, 0f);
    var created = parties.createParty(alice, "RaceMix-" + round, "TownA", 101, "Stage1", 1, 2, "", false);
    check(parties.requestJoinParty(bob, "Alice", "").status() == PartyModels.Status.OK, "mix Bob req");
    check(parties.invite(alice, "Carol").status() == PartyModels.Status.OK, "mix Carol invite");
    rxPkts.values().forEach(List::clear);

    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch go = new CountDownLatch(1);
    AtomicReference<PartyModels.ActionResult> rJoin = new AtomicReference<>();
    AtomicReference<PartyModels.ActionResult> rInvite = new AtomicReference<>();
    Thread t1 = new Thread(() -> {
      ready.countDown();
      awaitLatch(go);
      rJoin.set(parties.acceptJoinParty(alice, "Bob", true));
    });
    Thread t2 = new Thread(() -> {
      ready.countDown();
      awaitLatch(go);
      rInvite.set(parties.respondInvite(carol, 0));
    });
    t1.start();
    t2.start();
    awaitLatch(ready);
    go.countDown();
    joinThread(t1);
    joinThread(t2);

    var snap = parties.getPartyInfo(created.party().partySerial());
    check(snap != null && snap.members().size() == 2,
        "mix race round " + round + " size must stay 2");
    boolean bobJoined = parties.getMyPartyInfo(102) != null;
    boolean carolJoined = parties.getMyPartyInfo(103) != null;
    check(bobJoined ^ carolJoined, "mix race round " + round + " exactly one joined");
    if (carolJoined) {
      check(rInvite.get().status() == PartyModels.Status.OK
          && decodeAcceptResults(rxPkts.getOrDefault(103, List.of())).equals(List.of(0)),
          "mix race round " + round + " Carol won with OP_S2C_ACCEPT(0)");
    } else {
      check(rInvite.get().status() == PartyModels.Status.PARTY_FULL
          && decodeAcceptResults(rxPkts.getOrDefault(103, List.of())).equals(List.of(4)),
          "mix race round " + round + " Carol lost with PARTY_FULL and OP_S2C_ACCEPT(4)");
    }
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while awaiting latch", ex);
    }
  }

  private static void joinThread(Thread thread) {
    try {
      thread.join(5000L);
      check(!thread.isAlive(), "race worker thread did not finish in time");
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while joining thread", ex);
    }
  }

  private static void testPartyDungeonRuntimeSyncAndConcurrency() {
    testRuntimeLeaderTransferLeaveAndDropSync();
    testRuntimeCombatOutsiderAndDepartedGuard();
    testRuntimeDropAndVitalsGuards();
    testRuntimeLootRuleAndConfigJoinGuards();
    testConcurrentEnterWaitingSingleRunId();
    testConcurrentMemberMutationWithDropsAndDamage();
    testPartyParallelMazeAndReconnectLoop();
  }

  private static void testRuntimeLeaderTransferLeaveAndDropSync() {
    SessionManager sessions = new SessionManager();
    PartyRuntimeService parties =
        new PartyRuntimeService(sessions, new RoomInviteLobbyService(), st -> true, (p, pk) -> {});
    Session alice = makeSession(sessions, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 102, "Bob", "TownA", "S1", 5f, 0f);
    Session carol = makeSession(sessions, 103, "Carol", "TownA", "S1", 8f, 0f);
    var created = parties.createParty(alice, "SyncRun", "TownA", 101, "TownA", 2, 4, "", false);
    int partySerial = created.party().partySerial();
    check(parties.invite(alice, "Bob").status() == PartyModels.Status.OK, "syncA invite Bob");
    check(parties.respondInvite(bob, 0).status() == PartyModels.Status.OK, "syncA Bob accept");
    check(parties.setLootRule(alice, LootRule.LEADER_MASTER).status() == PartyModels.Status.OK,
        "syncA set LEADER_MASTER");
    parties.setReady(alice, true);
    parties.setReady(bob, true);
    check(parties.startEnterWaiting(alice, 1).status() == PartyModels.Status.OK, "syncA start run");

    check(parties.transferLeader(alice, "Bob").status() == PartyModels.Status.OK,
        "syncA transfer leader to Bob");
    check(parties.leave(alice).status() == PartyModels.Status.OK, "syncA Alice leaves");

    PartyDungeonSync ds = parties.dungeonSync();
    var dropMaster = ds.assignDrop(partySerial, "syncA-master-1", "Relic_A", 1, 102);
    check(dropMaster != null && dropMaster.ownerCharId() == 102,
        "syncA LEADER_MASTER drop must go to 102 after ex-leader 101 left, got "
            + (dropMaster == null ? "null" : dropMaster.ownerCharId()));
    var runSnap = ds.snapshot(partySerial);
    check(runSnap != null && !runSnap.memberVitals().containsKey(101)
        && runSnap.memberVitals().containsKey(102), "syncA vitals removed 101 and kept 102");

    startNextLootRun(parties, bob, partySerial, LootRule.ROUND_ROBIN);
    for (int i = 0; i < 6; i++) {
      var d = ds.assignDrop(partySerial, "syncA-rr-" + i, "Gem_A", 1, 102);
      check(d != null && d.rule() == LootRule.ROUND_ROBIN && d.ownerCharId() == 102,
          "syncA ROUND_ROBIN only assigns to 102");
    }
    startNextLootRun(parties, bob, partySerial, LootRule.RANDOM);
    for (int i = 0; i < 12; i++) {
      var d = ds.assignDrop(partySerial, "syncA-rand-" + i, "Gem_B", 1, 102);
      check(d != null && d.rule() == LootRule.RANDOM && d.ownerCharId() == 102,
          "syncA RANDOM only assigns to 102");
    }

    // Also verify kick removes kicked member from active run drops and vitals.
    check(ds.completeRun(partySerial).completed(), "syncA complete first run");
    check(parties.invite(bob, "Carol").status() == PartyModels.Status.OK, "syncA invite Carol");
    check(parties.respondInvite(carol, 0).status() == PartyModels.Status.OK, "syncA Carol accept");
    check(parties.setLootRule(bob, LootRule.ROUND_ROBIN).status() == PartyModels.Status.OK,
        "syncA reset ROUND_ROBIN");
    parties.setReady(bob, true);
    parties.setReady(carol, true);
    check(parties.startEnterWaiting(bob, 2).status() == PartyModels.Status.OK, "syncA start run 2");
    check(parties.kick(bob, "Carol").status() == PartyModels.Status.OK, "syncA kick Carol mid-run");
    for (int i = 0; i < 6; i++) {
      var d = ds.assignDrop(partySerial, "syncA-kick-" + i, "Gem_C", 1, 102);
      check(d != null && d.ownerCharId() == 102, "syncA kicked 103 never receives drops");
    }
    check(!ds.snapshot(partySerial).memberVitals().containsKey(103),
        "syncA kicked 103 removed from vitals");
  }

  private static void startNextLootRun(
      PartyRuntimeService parties, Session leader, int serial, LootRule rule) {
    check(parties.dungeonSync().completeRun(serial).completed(), "settle before selecting " + rule);
    check(parties.setLootRule(leader, rule).status() == PartyModels.Status.OK, "idle rule " + rule);
    parties.setReady(leader, true);
    check(parties.startEnterWaiting(leader, 1).status() == PartyModels.Status.OK, "start " + rule);
  }

  private static void testRuntimeCombatOutsiderAndDepartedGuard() {
    SessionManager sessions = new SessionManager();
    PartyRuntimeService parties =
        new PartyRuntimeService(sessions, new RoomInviteLobbyService(), st -> true, (p, pk) -> {});
    Session alice = makeSession(sessions, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 102, "Bob", "TownA", "S1", 5f, 0f);
    Session carol = makeSession(sessions, 103, "Carol", "TownA", "S1", 8f, 0f);
    var created = parties.createParty(alice, "CombatRun", "TownA", 101, "TownA", 2, 4, "", false);
    int partySerial = created.party().partySerial();
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);
    parties.setReady(alice, true);
    parties.setReady(bob, true);
    check(parties.startEnterWaiting(alice, 1).status() == PartyModels.Status.OK, "syncB start run");

    PartyDungeonSync ds = parties.dungeonSync();
    AtomicInteger hpEvents = new AtomicInteger();
    ds.setListener(new PartyDungeonSync.DungeonEventListener() {
      @Override public void onMonsterHpChanged(
          PartyDungeonSync.RunSnapshot run, PartyDungeonSync.MonsterHpSnapshot m, int atk) {
        hpEvents.incrementAndGet();
      }
    });
    check(ds.advanceWave(partySerial, 1, Map.of(9001, 500L)) != null, "syncB spawn monster 9001");
    check(parties.transferLeader(alice, "Bob").status() == PartyModels.Status.OK, "syncB transfer");
    check(parties.leave(alice).status() == PartyModels.Status.OK, "syncB Alice leaves");

    check(ds.applyMonsterDamage(partySerial, 9001, 100L, carol.characterId()) == null,
        "syncB outsider Carol(103) damage must be rejected");
    check(ds.applyMonsterDamage(partySerial, 9001, 100L, alice.characterId()) == null,
        "syncB departed Alice(101) damage must be rejected");
    check(hpEvents.get() == 0 && ds.snapshot(partySerial).monsters().get(9001).hp() == 500L,
        "syncB rejected attacks keep HP=500 and fire 0 listener events");

    var bobHit = ds.applyMonsterDamage(partySerial, 9001, 120L, bob.characterId());
    check(bobHit != null && bobHit.hp() == 380L && hpEvents.get() == 1,
        "syncB in-party Bob(102) damage succeeds with HP=380");
  }

  private static void testRuntimeDropAndVitalsGuards() {
    SessionManager sessions = new SessionManager();
    PartyRuntimeService parties =
        new PartyRuntimeService(sessions, new RoomInviteLobbyService(), st -> true, (p, pk) -> {});
    Session alice = makeSession(sessions, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 102, "Bob", "TownA", "S1", 5f, 0f);
    Session carol = makeSession(sessions, 103, "Carol", "TownA", "S1", 8f, 0f);
    Session dave = makeSession(sessions, 104, "Dave", "TownA", "S1", 12f, 0f);
    Session eve = makeSession(sessions, 105, "Eve", "TownA", "S1", 16f, 0f);
    int partySerial =
        parties.createParty(alice, "GuardRun", "TownA", 101, "TownA", 2, 4, "", false).party().partySerial();
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);
    parties.invite(alice, "Carol");
    parties.respondInvite(carol, 0);
    parties.invite(alice, "Dave");
    parties.respondInvite(dave, 0);
    check(parties.setLootRule(alice, LootRule.ROUND_ROBIN).status() == PartyModels.Status.OK,
        "guard set ROUND_ROBIN");
    parties.setReady(alice, true);
    parties.setReady(bob, true);
    parties.setReady(carol, true);
    parties.setReady(dave, true);
    check(parties.startEnterWaiting(alice, 1).status() == PartyModels.Status.OK, "guard start run");

    PartyDungeonSync ds = parties.dungeonSync();
    AtomicInteger dropEvents = new AtomicInteger();
    AtomicInteger vitalsEvents = new AtomicInteger();
    ds.setListener(new PartyDungeonSync.DungeonEventListener() {
      @Override public void onDropAssigned(
          PartyDungeonSync.RunSnapshot run, PartyDungeonSync.DropAssignment drop) {
        dropEvents.incrementAndGet();
      }
      @Override public void onMemberVitalsChanged(
          PartyDungeonSync.RunSnapshot run, PartyDungeonSync.MemberVitals vitals) {
        vitalsEvents.incrementAndGet();
      }
    });

    check(parties.kick(alice, "Carol").status() == PartyModels.Status.OK, "guard kick Carol");
    check(parties.leave(dave).status() == PartyModels.Status.OK, "guard Dave leaves");

    var firstDrop = ds.assignDrop(partySerial, "guard-drop-1", "Sword_G", 1, alice.characterId());
    var dupDrop = ds.assignDrop(partySerial, "guard-drop-1", "Sword_G", 1, bob.characterId());
    check(firstDrop != null && firstDrop.ownerCharId() == 101 && dupDrop != null
        && dupDrop.ownerCharId() == 101 && dropEvents.get() == 1,
        "guard active drop and idempotent replay");

    check(ds.assignDrop(partySerial, "guard-kick", "Gem", 1, carol.characterId()) == null,
        "guard kicked Carol assignDrop rejected");
    check(ds.assignDrop(partySerial, "guard-leave", "Gem", 1, dave.characterId()) == null,
        "guard departed Dave assignDrop rejected");
    check(ds.assignDrop(partySerial, "guard-outsider", "Gem", 1, eve.characterId()) == null,
        "guard outsider Eve assignDrop rejected");
    check(ds.assignDrop(partySerial, "guard-drop-1", "Sword_G", 1, eve.characterId()) == null,
        "guard outsider replay of existing dropId rejected");
    check(dropEvents.get() == 1 && ds.snapshot(partySerial).drops().size() == 1,
        "guard rejected assignDrop writes no drop and fires 0 callbacks");

    var secondDrop = ds.assignDrop(partySerial, "guard-drop-2", "Shield_G", 1, bob.characterId());
    check(secondDrop != null && secondDrop.ownerCharId() == 102 && dropEvents.get() == 2,
        "guard roundRobinCursor not advanced by rejected callers");

    var activeVitals = ds.syncMemberVitals(partySerial, alice.characterId(), 800L, 1000L, 300, 500);
    check(activeVitals != null && activeVitals.hp() == 800L && vitalsEvents.get() == 1,
        "guard active syncMemberVitals succeeds");

    check(ds.completeRun(partySerial).completed(), "guard completeRun");
    var frozenSnap = ds.snapshot(partySerial);
    int dropsAfterComplete = dropEvents.get();
    int vitalsAfterComplete = vitalsEvents.get();

    check(ds.assignDrop(partySerial, "guard-post-new", "Orb_G", 1, alice.characterId()) == null,
        "guard post-complete new assignDrop rejected");
    check(ds.assignDrop(partySerial, "guard-drop-1", "Sword_G", 1, alice.characterId()) == null,
        "guard post-complete existing dropId assignDrop rejected");
    check(ds.syncMemberVitals(partySerial, alice.characterId(), 120L, 1000L, 40, 500) == null,
        "guard post-complete syncMemberVitals rejected");
    var snapAfterRejected = ds.snapshot(partySerial);
    check(dropEvents.get() == dropsAfterComplete && vitalsEvents.get() == vitalsAfterComplete
        && snapAfterRejected.drops().equals(frozenSnap.drops())
        && snapAfterRejected.memberVitals().equals(frozenSnap.memberVitals()),
        "guard post-complete drops and vitals remain frozen with 0 callbacks");

    var updatedParty = parties.syncMemberInfo(alice, 650L, 1000L, 210, 500, 35, 3);
    var aliceMember = updatedParty.members().stream()
        .filter(m -> m.characterId() == alice.characterId()).findFirst().orElse(null);
    check(aliceMember != null && aliceMember.hp() == 650L && aliceMember.mp() == 210
        && aliceMember.level() == 35 && aliceMember.classType() == 3,
        "guard post-complete syncMemberInfo still updates PartySnapshot");
    check(vitalsEvents.get() == vitalsAfterComplete
        && ds.snapshot(partySerial).memberVitals().equals(frozenSnap.memberVitals()),
        "guard post-complete syncMemberInfo does not mutate run vitals or fire callback");
  }

  private static void testRuntimeLootRuleAndConfigJoinGuards() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rxPackets = new HashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(sessions, new RoomInviteLobbyService(),
        st -> true, (peer, pkt) ->
            rxPackets.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt));
    Session alice = makeSession(sessions, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 102, "Bob", "TownA", "S1", 5f, 0f);
    Session carol = makeSession(sessions, 103, "Carol", "TownA", "S1", 8f, 0f);
    Session dave = makeSession(sessions, 104, "Dave", "TownA", "S1", 12f, 0f);
    var created = parties.createParty(alice, "CfgRun", "TownA", 101, "TownA", 2, 4, "", false);
    int partySerial = created.party().partySerial();
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);
    // Queue a pending invite for Carol and a pending join request for Dave before starting the run.
    check(parties.invite(alice, "Carol").status() == PartyModels.Status.OK, "syncC pre-run invite Carol");
    check(parties.requestJoinParty(dave, "Alice", "").status() == PartyModels.Status.OK,
        "syncC pre-run join req Dave");
    check(parties.setLootRule(alice, LootRule.FREE_FOR_ALL).status() == PartyModels.Status.OK,
        "syncC initial FFA");
    parties.setReady(alice, true);
    parties.setReady(bob, true);
    check(parties.startEnterWaiting(alice, 1).status() == PartyModels.Status.OK, "syncC start run");

    PartyDungeonSync ds = parties.dungeonSync();
    var dFfa = ds.assignDrop(partySerial, "syncC-ffa", "Item_1", 1, 101);
    check(dFfa != null && dFfa.freeForAll() && dFfa.rule() == LootRule.FREE_FOR_ALL
        && dFfa.ownerCharId() == 101, "syncC initial drop FFA");
    var lockedRule = parties.setLootRule(alice, LootRule.LEADER_MASTER);
    check(lockedRule.status() == PartyModels.Status.INVALID_STATE && lockedRule.code() == 9
        && "RUN_IN_PROGRESS".equals(lockedRule.message()), "syncC active loot rule is locked");
    var stillFree = ds.assignDrop(partySerial, "syncC-ffa-2", "Item_2", 1, 102);
    check(stillFree != null && stillFree.freeForAll() && stillFree.rule() == LootRule.FREE_FOR_ALL
        && stillFree.ownerCharId() == 102,
        "syncC a denied rule change does not change the next drop");

    rxPackets.values().forEach(List::clear);
    var cfgBlocked = parties.changePartyInfo(
        alice, partySerial, "HackedTitle", "TownB", 999, 5, 4, "pw", true);
    check(cfgBlocked.status() == PartyModels.Status.INVALID_STATE && cfgBlocked.code() == 9
        && "RUN_IN_PROGRESS".equals(cfgBlocked.message()),
        "syncC runtime changePartyInfo returns INVALID_STATE(RUN_IN_PROGRESS)");
    check("CfgRun".equals(parties.getPartyInfo(partySerial).title()),
        "syncC party title unchanged while run active");
    List<Packet> alicePkts = rxPackets.getOrDefault(101, List.of());
    Packet failCfgPkt = alicePkts.stream()
        .filter(pk -> pk.opcode() == PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT)
        .findFirst().orElse(null);
    check(failCfgPkt != null && new PacketReader(failCfgPkt.body()).u32() == 9,
        "syncC failure OP_S2C_CHANGE_PARTY_INFO_RESULT sent with code 9");

    // Mid-run join guards: invite, respondInvite, requestJoinParty, acceptJoinParty.
    check(parties.invite(alice, "Dave").status() == PartyModels.Status.INVALID_STATE,
        "syncC runtime invite rejected");
    var respBlocked = parties.respondInvite(carol, 0);
    check(respBlocked.status() == PartyModels.Status.INVALID_STATE
        && "RUN_IN_PROGRESS".equals(respBlocked.message())
        && parties.getMyPartyInfo(103) == null, "syncC runtime respondInvite rejected");
    var reqBlocked = parties.requestJoinParty(carol, "Alice", "");
    check(reqBlocked.status() == PartyModels.Status.INVALID_STATE
        && "RUN_IN_PROGRESS".equals(reqBlocked.message()), "syncC runtime requestJoinParty rejected");
    var accBlocked = parties.acceptJoinParty(alice, "Dave", true);
    check(accBlocked.status() == PartyModels.Status.INVALID_STATE
        && "RUN_IN_PROGRESS".equals(accBlocked.message())
        && parties.getMyPartyInfo(104) == null, "syncC runtime acceptJoinParty rejected");

    check(ds.completeRun(partySerial).completed(), "syncC completeRun");
    var cfgOk = parties.changePartyInfo(
        alice, partySerial, "AfterComplete", "TownA", 101, 3, 4, "", false);
    check(cfgOk.status() == PartyModels.Status.OK
        && "AfterComplete".equals(parties.getPartyInfo(partySerial).title()),
        "syncC changePartyInfo allowed after completeRun");
    check(parties.setLootRule(alice, LootRule.LEADER_MASTER).status() == PartyModels.Status.OK,
        "syncC select master loot between runs");
    parties.setReady(alice, true);
    parties.setReady(bob, true);
    check(parties.startEnterWaiting(alice, 1).status() == PartyModels.Status.OK, "syncC start master run");
    var dMaster = ds.assignDrop(partySerial, "syncC-master", "Item_2", 1, 102);
    check(dMaster != null && !dMaster.freeForAll() && dMaster.rule() == LootRule.LEADER_MASTER
        && dMaster.ownerCharId() == 101, "syncC new run honors its new rule");
  }

  private static void testConcurrentEnterWaitingSingleRunId() {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      for (int round = 0; round < 50; round++) {
        var f = makeThreeMemberParty();
        f.parties().setReady(f.alice(), true);
        f.parties().setReady(f.bob(), true);
        List<String> startedRunIds = new CopyOnWriteArrayList<>();
        f.parties().dungeonSync().setListener(new PartyDungeonSync.DungeonEventListener() {
          @Override public void onRunStarted(PartyDungeonSync.RunSnapshot run) {
            startedRunIds.add(run.runId());
          }
        });
        CountDownLatch gate = new CountDownLatch(1);
        Future<?> t1 = pool.submit(() -> {
          awaitLatch(gate);
          f.parties().startEnterWaiting(f.alice(), 1);
        });
        Future<?> t2 = pool.submit(() -> {
          awaitLatch(gate);
          f.parties().setReady(f.carol(), true);
        });
        gate.countDown();
        waitFuture(t1, "concurrent enterWaiting t1 round " + round);
        waitFuture(t2, "concurrent enterWaiting t2 round " + round);
        var snap = f.parties().dungeonSync().snapshot(f.partySerial());
        check(snap != null, "concurrent enterWaiting round " + round + " created run");
        check(startedRunIds.size() == 1 && snap.runId().equals(startedRunIds.get(0)),
            "concurrent enterWaiting round " + round + " produced exactly 1 runId, got "
                + startedRunIds.size());
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void testConcurrentMemberMutationWithDropsAndDamage() {
    ExecutorService pool = Executors.newFixedThreadPool(3);
    try {
      for (int round = 0; round < 50; round++) {
        var f = makeThreeMemberParty();
        f.parties().setLootRule(f.alice(), LootRule.ROUND_ROBIN);
        f.parties().setReady(f.alice(), true);
        f.parties().setReady(f.bob(), true);
        f.parties().setReady(f.carol(), true);
        check(f.parties().startEnterWaiting(f.alice(), 1).status() == PartyModels.Status.OK,
            "concurrent mutate round " + round + " start ok");
        PartyDungeonSync ds = f.parties().dungeonSync();
        ds.advanceWave(f.partySerial(), 1, Map.of(9001, 10_000L));
        CountDownLatch gate = new CountDownLatch(1);
        int rIdx = round;
        Future<?> mutator = pool.submit(() -> {
          awaitLatch(gate);
          f.parties().transferLeader(f.alice(), "Bob");
          f.parties().setLootRule(f.bob(), (rIdx % 2 == 0) ? LootRule.LEADER_MASTER : LootRule.RANDOM);
          f.parties().kick(f.bob(), "Carol");
          f.parties().leave(f.alice());
        });
        Future<?> dropper = pool.submit(() -> {
          awaitLatch(gate);
          for (int i = 0; i < 10; i++) {
            var d = ds.assignDrop(f.partySerial(), "c-" + rIdx + "-" + i, "Orb", 1, 2);
            check(d != null && Set.of(1, 2, 3).contains(d.ownerCharId()),
                "concurrent drop owner valid");
          }
        });
        Future<?> attacker = pool.submit(() -> {
          awaitLatch(gate);
          for (int i = 0; i < 10; i++) {
            check(ds.applyMonsterDamage(f.partySerial(), 9001, 10L, 999) == null,
                "concurrent outsider 999 always rejected");
            ds.applyMonsterDamage(f.partySerial(), 9001, 10L, 2);
            ds.applyMonsterDamage(f.partySerial(), 9001, 10L, 1);
          }
        });
        gate.countDown();
        waitFuture(mutator, "concurrent mutator round " + round);
        waitFuture(dropper, "concurrent dropper round " + round);
        waitFuture(attacker, "concurrent attacker round " + round);
        // After all mutations complete, only Bob(2) remains in the party.
        var finalDrop = ds.assignDrop(f.partySerial(), "final-" + round, "Crown", 1, 2);
        check(finalDrop != null && finalDrop.ownerCharId() == 2,
            "concurrent round " + round + " final drop must go to sole survivor Bob(2)");
        check(ds.applyMonsterDamage(f.partySerial(), 9001, 10L, 1) == null
            && ds.applyMonsterDamage(f.partySerial(), 9001, 10L, 3) == null,
            "concurrent round " + round + " departed 1 and kicked 3 rejected");
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void waitFuture(Future<?> future, String label) {
    try {
      future.get(5, TimeUnit.SECONDS);
    } catch (Exception ex) {
      throw new AssertionError(label + " failed", ex);
    }
  }

  private static void testAoiDefaultsAndMovementBroadcast() {
    check(VillagePositionStream.isEnabled(), "AOI position stream enabled by default");
    check(VillagePositionStream.spatialAoiEnabled(), "spatial AOI enabled by default");
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    VillagePositionStream stream =
        new VillagePositionStream(sm, (p, pk) -> rx.computeIfAbsent(p.characterId(),
            k -> new ArrayList<>()).add(pk), System::nanoTime, 10.0);
    Session alice = makeSession(sm, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sm, 2, "Bob", "TownA", "S1", 20f, 0f);
    Session far = makeSession(sm, 3, "Carol", "TownA", "S1", 2000f, 0f);
    Session otherTown = makeSession(sm, 4, "Dave", "TownB", "S1", 10f, 0f);

    Packet posPkt = VillagePositionStream.encodePositionSync(alice.playerSerial(), new float[] {5f, 1f,
        6f}, 42);
    Packet dirPkt = VillagePositionStream.encodeDirectionSync(alice.playerSerial(), new float[] {6f, 1f,
        7f}, (short) 1, (short) 0, (short) 1, (short) 0);
    Packet actPkt = VillagePositionStream.encodeActionSync(alice.playerSerial(),
        new ActionSync(alice.playerSerial(), 9, 777, Map.of("k", "v"), 7f, 1f, 8f, (short) 1, (short) 0,
            (short) 0, (short) 1, 100, 123, 8, 50, false));
    Packet spoofPkt = VillagePositionStream.encodePositionSync(bob.playerSerial(), new float[] {99f, 0f,
        99f}, 43);

    check(stream.onMovementUplink(alice, posPkt) == 1, "0xA8B2 sent only to nearby Bob");
    check(stream.onMovementUplink(alice, dirPkt) == 1, "0x1379 sent only to nearby Bob");
    check(stream.onMovementUplink(alice, actPkt) == 1, "0x66DC sent only to nearby Bob");
    check(stream.onMovementUplink(alice, spoofPkt) == 0, "spoofed actor serial rejected");
    List<Packet> bobPkts = rx.get(2);
    check(bobPkts.size() == 3 && !rx.containsKey(1) && !rx.containsKey(3) && !rx.containsKey(4),
        "AOI isolation exact");
    check(VillagePositionStream.decodePositionSync(bobPkts.get(0).body()).x() == 5f,
        "0xA8B2 wire roundtrip");
    check(VillagePositionStream.decodeDirectionSync(bobPkts.get(1).body()).dirX() == 1,
        "0x1379 wire roundtrip");
    check("v".equals(VillagePositionStream.decodeActionSync(bobPkts.get(2).body()).params().get("k")),
        "0x66DC params roundtrip");
    check(far.characterId() == 3 && otherTown.characterId() == 4, "far and otherTown untouched");
  }

  private static void testPartyWireEncodingAndRealCharacterSnapshots() {
    SessionManager sm = new SessionManager();
    Session alpha = makeSession(sm, 501, "acc_alpha", "TownA", "S1", 0f, 0f);
    Session beta = makeSession(sm, 502, "acc_beta", "TownA", "S1", 5f, 0f);
    Session gamma = makeSession(sm, 503, "acc_gamma", "TownB", "S1", 10f, 0f);

    Map<Integer, MemberProfile> profiles = Map.of(
        501, new MemberProfile("BladeMaster", 4, 65, 18500L, 22000L, 3100, 4000, 950000L, 18500, 420, 88, 3, true),
        502, new MemberProfile("ShadowMage", 7, 58, 14200L, 16000L, 2900, 3500, 720000L, 14100, 310, 64, 2, false),
        503, new MemberProfile("FrostArcher", 9, 60, 15100L, 17500L, 2500, 3000, 810000L, 16200, 355, 72, 1, true));

    Map<Integer, List<Packet>> rx = new HashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(
        sm, new RoomInviteLobbyService(), st -> true,
        (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        s -> profiles.get(s.characterId()));

    var created = parties.createParty(alpha, "AbyssRun", "TownA", 77, "TownA", 3, 4, "sec", false);
    check(created.status() == PartyModels.Status.OK, "real profile createParty ok");
    int partySerial = created.party().partySerial();
    parties.setLootRule(alpha, LootRule.ROUND_ROBIN);

    // 1. Verify 0x901F (PartyInfoResult) byte-for-byte decode
    Packet infoPkt = lastPacketOf(rx.get(501), PartyModels.OP_S2C_PARTY_INFO_RESULT);
    decodeAndVerifyPartyInfoResult(infoPkt, partySerial, "AbyssRun", "TownA", "TownA", "3",
        1, 4, true, true, "", false, List.of("BladeMaster"), List.of(4), List.of(65),
        List.of(18500L), List.of(22000L), List.of(3100), List.of(4000));

    // 2. Verify 0xFE29 (PlayerListForInviteResult) byte-for-byte decode
    parties.handle(alpha, new Packet(PartyModels.OP_C2S_REQUEST_PLAYER_LIST_FOR_INVITE, new byte[0]));
    Packet playerListPkt = lastPacketOf(rx.get(501), PartyModels.OP_S2C_PLAYER_LIST_FOR_INVITE_RESULT);
    decodeAndVerifyPlayerListForInvite(playerListPkt, Map.of(
        "ShadowMage", new int[] {7, 58},
        "FrostArcher", new int[] {9, 60}));

    // 3. Invite by real character name & verify 0xE1DD (Invite) byte-for-byte decode
    check(parties.invite(alpha, "acc_beta").status() == PartyModels.Status.TARGET_OFFLINE,
        "invite by raw account name must fail when character name differs");
    check(parties.invite(alpha, "ShadowMage").status() == PartyModels.Status.OK,
        "invite by real character name succeeds");
    Packet invitePkt = lastPacketOf(rx.get(502), PartyModels.OP_S2C_INVITE);
    decodeAndVerifyInvite(invitePkt, 0, "BladeMaster", "ShadowMage", "AbyssRun",
        3, true, "TownA", 3, 4, 18500, 950000L, 420, 88, 65, true);

    // 4. Accept invite & verify 0xF224 (Add) byte-for-byte decode
    check(parties.respondInvite(beta, 0).status() == PartyModels.Status.OK, "ShadowMage accepts invite");
    Packet addPkt = lastPacketOf(rx.get(501), PartyModels.OP_S2C_ADD);
    decodeAndVerifyAdd(addPkt, beta.playerSerial(), "ShadowMage", 58, 14200L, 16000L,
        2900, 3500, "TownA", 7, 2, false, 720000L, 310, 64);

    // 5. Verify 0x1691 (PartyInfoListResult) byte-for-byte decode (no duplicate 4-byte struct header)
    PacketWriter listW = new PacketWriter().u32(10).u32(0).u8(0);
    PartyModels.writeWString(listW, "");
    listW.u32(0);
    PartyModels.writeWString(listW, "");
    listW.u32(0);
    parties.handle(gamma, new Packet(PartyModels.OP_C2S_REQUEST_PARTY_INFO_LIST, listW.toByteArray()));
    Packet listPkt = lastPacketOf(rx.get(503), PartyModels.OP_S2C_PARTY_INFO_LIST_RESULT);
    decodeAndVerifyPartyInfoList(listPkt, partySerial, "AbyssRun", 1,
        List.of("BladeMaster", "ShadowMage"), List.of(4, 7), List.of(65, 58));

    // 6. Verify join request, accept join, transfer leader, and kick by real character names
    check(parties.requestJoinParty(gamma, "BladeMaster", "sec").status() == PartyModels.Status.OK,
        "requestJoinParty matches leader by real character name");
    check(parties.acceptJoinParty(alpha, "FrostArcher", true).status() == PartyModels.Status.OK,
        "acceptJoinParty matches requester by real character name");
    check(parties.transferLeader(alpha, "ShadowMage").status() == PartyModels.Status.OK,
        "transferLeader matches member by real character name");
    check(parties.kick(beta, "FrostArcher").status() == PartyModels.Status.OK,
        "kick matches member by real character name");

    // 7. Verify explicit PartySnapshot.benefitType string round-trip in 0x901F
    var snapWithBenefit = new PartyModels.PartySnapshot(
        partySerial, "", "BenefitParty", "TownA", 77, "TownA", 2, 4, false, true,
        LootRule.ROUND_ROBIN, 501, "BladeMaster", false, 0,
        created.party().members(), "PC_CAFE_BUFF");
    decodeAndVerifyPartyInfoResult(
        PartyModels.encodePartyInfoResult(snapWithBenefit, true),
        partySerial, "BenefitParty", "TownA", "TownA", "2", 1, 4, true, false,
        "PC_CAFE_BUFF", true, List.of("BladeMaster"), List.of(4), List.of(65),
        List.of(18500L), List.of(22000L), List.of(3100), List.of(4000));

    // 8. Verify GameContext production constructor reads CharacterDao + Session live status/vitals
    verifyGameContextCharacterProfileResolution();
  }

  private static void verifyGameContextCharacterProfileResolution() {
    Path dir = null;
    try {
      dir = Files.createTempDirectory("jfzr-party-ctx-");
      Path dbPath = dir.resolve("party-ctx.db");
      Path emptyRes = Files.createDirectories(dir.resolve("res"));
      try (Database ctxDb = new Database(dbPath.toString())) {
        ctxDb.applySchema();
        try (Connection conn = ctxDb.open(); Statement st = conn.createStatement()) {
          st.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
          st.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, Id TEXT,"
              + " _parent_table TEXT, _parent_row_id TEXT, _ordinal INTEGER)");
          st.executeUpdate("INSERT INTO account(id,login,password_hash,publisher) VALUES(701,'login_user_1','h','t')");
          st.executeUpdate("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,dia,"
              + "created_at,updated_at) VALUES(701,701,0,'CrimsonBlade',6,70,0,0,0,'2026-01-01','2026-01-01')");
        }
        try (GameContext ctx = openSlashContext(ctxDb, emptyRes)) {
          PartyRuntimeService liveParties = new PartyRuntimeService(ctx);
          Session s = makeSession(ctx.sessions(), 701, "login_user_1", "TownA", "S1", 0f, 0f);
          s.actorStatusValues(Map.of(
              "MaxHp", 32000.0,
              "MaxMp", 4500.0,
              "TierAttackPower", 21000.0,
              "VillageDps", 1250000.0,
              "OverPower", 510.0,
              "Fatigue", 95.0,
              "BenefitType", 2.0,
              "IsOvercome", 1.0));
          s.combatPlayerHp(29000.0);
          s.combatPlayerMp(3800.0);
          var res = liveParties.createParty(s, "LiveRun", "TownA", 1, "TownA", 1, 4, "", false);
          check(res.status() == PartyModels.Status.OK, "GameContext createParty ok");
          var member = res.party().members().get(0);
          check("CrimsonBlade".equals(member.name())
              && !"login_user_1".equals(member.name()),
              "GameContext resolver uses real CharacterDao name, got " + member.name());
          check(member.classType() == 6 && member.level() == 70,
              "GameContext resolver uses real classId=6 level=70");
          check(member.hp() == 29000L && member.maxHp() == 32000L
              && member.mp() == 3800 && member.maxMp() == 4500,
              "GameContext resolver uses real session HP/MP vitals");
          check(member.tierAttackPower() == 21000 && member.overPower() == 510
              && member.dps() == 1250000L && member.fatigue() == 95
              && member.benefitType() == 2 && member.isOvercome(),
              "GameContext resolver uses real combat status metrics");
        }
      }
    } catch (Exception ex) {
      throw new AssertionError("verifyGameContextCharacterProfileResolution failed", ex);
    } finally {
      if (dir != null) {
        try {
          Files.deleteIfExists(dir.resolve("party-ctx.db"));
          Files.deleteIfExists(dir.resolve("res"));
          Files.deleteIfExists(dir);
        } catch (Exception ignored) {
          // Best-effort cleanup of temp directory.
        }
      }
    }
  }

  private static Packet lastPacketOf(List<Packet> packets, int opcode) {
    check(packets != null, "packet list missing for opcode 0x" + Integer.toHexString(opcode));
    for (int i = packets.size() - 1; i >= 0; i--) {
      if (packets.get(i).opcode() == opcode) {
        return packets.get(i);
      }
    }
    throw new AssertionError("missing packet opcode 0x" + Integer.toHexString(opcode));
  }

  private static void decodeAndVerifyPartyInfoResult(
      Packet pkt, int expectedSerial, String expectedTitle, String expectedRegion,
      String expectedStage, String expectedDiff, int expectedMembers, int expectedMaxMembers,
      boolean expectedMine, boolean expectedHasPw, String expectedBenefit, boolean expectedAuto,
      List<String> names, List<Integer> classes, List<Integer> levels,
      List<Long> hps, List<Long> maxHps, List<Integer> mps, List<Integer> maxMps) {
    PacketReader r = new PacketReader(pkt.body());
    check(r.u16() == PartyModels.TAG_PARTY_INFO_FIELD, "0x901F top field tag");
    check(r.u16() == PartyModels.TAG_PARTY_INFO_TYPE, "0x901F top type tag");
    verifyPartyInfoBody(r, expectedSerial, expectedTitle, expectedRegion, expectedStage,
        expectedDiff, expectedMembers, expectedMaxMembers, expectedMine, expectedHasPw,
        expectedBenefit, expectedAuto, names, classes, levels, hps, maxHps, mps, maxMps);
    check(r.remaining() == 0, "0x901F remaining bytes must be 0, got " + r.remaining());
  }

  private static void verifyPartyInfoBody(
      PacketReader r, int expectedSerial, String expectedTitle, String expectedRegion,
      String expectedStage, String expectedDiff, int expectedMembers, int expectedMaxMembers,
      boolean expectedMine, boolean expectedHasPw, String expectedBenefit, boolean expectedAuto,
      List<String> names, List<Integer> classes, List<Integer> levels,
      List<Long> hps, List<Long> maxHps, List<Integer> mps, List<Integer> maxMps) {
    check((int) r.u32() == expectedSerial, "PartySerial match");
    check(expectedTitle.equals(PartyModels.readWString(r)), "Title match");
    check(expectedRegion.equals(PartyModels.readWString(r)), "Region match");
    check(expectedStage.equals(PartyModels.readWString(r)), "Stage match");
    check(expectedDiff.equals(PartyModels.readWString(r)), "Difficulty match");
    int memberCount = (int) r.u32();
    check(memberCount == expectedMembers, "MemberCount match");
    check((int) r.u32() == expectedMaxMembers, "MaxMemberCount match");
    check((r.u8() != 0) == expectedMine, "IsMyParty match");
    check(r.u16() == PartyModels.TAG_PARTY_MEMBERS_FIELD, "PartyMembers field tag");
    check(r.u16() == PartyModels.TAG_ARRAY_TYPE, "PartyMembers array type tag");
    check((int) r.u32() == memberCount, "PartyMembers array length");
    for (int i = 0; i < memberCount; i++) {
      check(r.u16() == OpcodeHash.hash16("item_" + i), "PartyMembers item_" + i + " tag");
      int elemType = r.u16();
      check(elemType == PartyModels.TAG_PARTY_MEMBER_TYPE
          && elemType != PartyModels.TAG_PARTY_INFO_TYPE,
          "PartyMembers elemType16 must not reuse TAG_PARTY_INFO_TYPE");
      r.u32(); // actorSerial
      check(names.get(i).equals(PartyModels.readWString(r)), "member name match");
      check((int) r.u32() == classes.get(i), "member classType match");
      check((int) r.u32() == levels.get(i), "member level match");
      long hp = r.u64();
      long maxHp = r.u64();
      int mp = (int) r.u32();
      int maxMp = (int) r.u32();
      if (hps != null) {
        check(hp == hps.get(i) && maxHp == maxHps.get(i)
            && mp == mps.get(i) && maxMp == maxMps.get(i), "member hp/mp match");
      }
      r.u8(); // isLeader
      r.u8(); // isReady
      PartyModels.readWString(r); // villageId
    }
    check((r.u8() != 0) == expectedHasPw, "HasPassword match");
    String benefit = PartyModels.readWString(r);
    check(expectedBenefit.equals(benefit)
        && !"FREE_FOR_ALL".equals(benefit) && !"ROUND_ROBIN".equals(benefit),
        "BenefitType must not be LootRule enum, got " + benefit);
    check((r.u8() != 0) == expectedAuto, "IsAutoAccept match");
  }

  private static void decodeAndVerifyPartyInfoList(
      Packet pkt, int expectedSerial, String expectedTitle, int expectedTotal,
      List<String> names, List<Integer> classes, List<Integer> levels) {
    PacketReader r = new PacketReader(pkt.body());
    check(r.u16() == PartyModels.TAG_PARTY_LIST_FIELD, "0x1691 PartyList field tag");
    check(r.u16() == PartyModels.TAG_ARRAY_TYPE, "0x1691 PartyList array type tag");
    int count = (int) r.u32();
    check(count == 1, "0x1691 page size");
    check(r.u16() == OpcodeHash.hash16("item_0"), "0x1691 item_0 tag");
    check(r.u16() == PartyModels.TAG_PARTY_INFO_TYPE, "0x1691 item_0 elemType16");
    // Must immediately read PartySerial, NOT a nested TAG_PARTY_INFO_FIELD (38743)
    verifyPartyInfoBody(r, expectedSerial, expectedTitle, "TownA", "TownA", "3",
        names.size(), 4, false, true, "", false, names, classes, levels, null, null, null, null);
    check((int) r.u32() == expectedTotal, "0x1691 TotalCount match");
    check(r.remaining() == 0, "0x1691 remaining bytes must be 0, got " + r.remaining());
  }

  private static void decodeAndVerifyInvite(
      Packet pkt, int expectedResult, String expectedInviter, String expectedInvitee,
      String expectedTitle, int expectedBenefit, boolean expectedHasPw, String expectedStage,
      int expectedDiff, int expectedClass, int expectedTierAp, long expectedDps,
      int expectedOverPower, int expectedFatigue, int expectedLevel, boolean expectedOvercome) {
    PacketReader r = new PacketReader(pkt.body());
    check((int) r.u32() == expectedResult, "0xE1DD Result");
    check(expectedInviter.equals(PartyModels.readWString(r)), "0xE1DD Inviter");
    check(expectedInvitee.equals(PartyModels.readWString(r)), "0xE1DD Invitee");
    check(expectedTitle.equals(PartyModels.readWString(r)), "0xE1DD Title");
    check((int) r.u32() == expectedBenefit, "0xE1DD InviterBenefitType");
    check((r.u8() != 0) == expectedHasPw, "0xE1DD HasPassword");
    check(expectedStage.equals(PartyModels.readWString(r)), "0xE1DD StageId");
    check((int) r.u32() == expectedDiff, "0xE1DD Difficulty");
    check((int) r.u32() == expectedClass, "0xE1DD InviterClassType");
    int tierAp = (int) r.u32();
    long dps = r.u64();
    int overPower = (int) r.u32();
    check(tierAp == expectedTierAp && overPower == expectedOverPower && tierAp != overPower,
        "0xE1DD InviterTierAttackPower vs InviterOverPower distinct");
    check(dps == expectedDps, "0xE1DD InviterDps");
    check((int) r.u32() == expectedFatigue, "0xE1DD InviterFatigue");
    check((int) r.u32() == expectedLevel, "0xE1DD InviterLevel");
    check((r.u8() != 0) == expectedOvercome, "0xE1DD InviterIsOvercome");
    check(r.remaining() == 0, "0xE1DD remaining bytes must be 0, got " + r.remaining());
  }

  private static void decodeAndVerifyPlayerListForInvite(
      Packet pkt, Map<String, int[]> expectedByName) {
    PacketReader r = new PacketReader(pkt.body());
    check(r.u16() == PartyModels.TAG_PLAYER_LIST_FIELD, "0xFE29 PlayerList field tag");
    check(r.u16() == PartyModels.TAG_ARRAY_TYPE, "0xFE29 PlayerList array type tag");
    int count = (int) r.u32();
    check(count == expectedByName.size(), "0xFE29 candidate count");
    Set<String> seen = new HashSet<>();
    for (int i = 0; i < count; i++) {
      check(r.u16() == OpcodeHash.hash16("item_" + i), "0xFE29 item_" + i + " tag");
      int elemType = r.u16();
      check(elemType == PartyModels.TAG_PLAYER_INFO_FOR_INVITE_TYPE
          && elemType != PartyModels.TAG_PARTY_INFO_TYPE,
          "0xFE29 elemType16 must not reuse TAG_PARTY_INFO_TYPE");
      String name = PartyModels.readWString(r);
      int cls = (int) r.u32();
      int lvl = (int) r.u32();
      PartyModels.readWString(r); // villageId
      int[] exp = expectedByName.get(name);
      check(exp != null && exp[0] == cls && exp[1] == lvl, "0xFE29 real character entry " + name);
      seen.add(name);
    }
    check(seen.equals(expectedByName.keySet()), "0xFE29 all real character names present");
    check(r.remaining() == 0, "0xFE29 remaining bytes must be 0, got " + r.remaining());
  }

  private static void decodeAndVerifyAdd(
      Packet pkt, int expectedSerial, String expectedName, int expectedLevel,
      long expectedHp, long expectedMaxHp, int expectedMp, int expectedMaxMp,
      String expectedVillage, int expectedClass, int expectedBenefit, boolean expectedOvercome,
      long expectedDps, int expectedOverPower, int expectedFatigue) {
    PacketReader r = new PacketReader(pkt.body());
    check((int) r.u32() == expectedSerial, "0xF224 NewMemberSerial");
    check(expectedName.equals(PartyModels.readWString(r)), "0xF224 NewMember");
    check((int) r.u32() == expectedLevel, "0xF224 NewMemberLevel");
    check(r.u64() == expectedHp && r.u64() == expectedMaxHp, "0xF224 Hp/MaxHp");
    check((int) r.u32() == expectedMp && (int) r.u32() == expectedMaxMp, "0xF224 Mp/MaxMp");
    check(expectedVillage.equals(PartyModels.readWString(r)), "0xF224 VillageId");
    check((int) r.u32() == expectedClass, "0xF224 ClassType");
    check(r.u16() == PartyModels.TAG_BUFFS_FIELD && r.u16() == PartyModels.TAG_ARRAY_TYPE
        && r.u32() == 0L, "0xF224 Buffs empty array");
    check((int) r.u32() == expectedBenefit, "0xF224 BenefitType");
    r.u32(); // VipPoint
    r.u32(); // CurrentVipStep
    check((r.u8() != 0) == expectedOvercome, "0xF224 IsOvercome");
    check(r.u64() == expectedDps, "0xF224 Dps");
    check((int) r.u32() == expectedOverPower, "0xF224 OverPower");
    check((int) r.u32() == expectedFatigue, "0xF224 Fatigue");
    check(r.remaining() == 0, "0xF224 remaining bytes must be 0, got " + r.remaining());
  }

  private static StageReferences.Maze makeSampleMazeConfig() {
    Map<Integer, ParallelMazeRules.Step> levels = new java.util.LinkedHashMap<>();
    levels.put(1, new ParallelMazeRules.Step(70, 1000, "Boss_1", 1000L, 0L, Map.of(), Map.of()));
    levels.put(2, new ParallelMazeRules.Step(70, 2000, "Boss_2", 5000L, 0L, Map.of(), Map.of()));
    levels.put(10, new ParallelMazeRules.Step(70, 10000, "Boss_10", 50000L, 0L, Map.of(), Map.of()));
    Map<Integer, ParallelMazeRules.Kind> kinds = new java.util.LinkedHashMap<>();
    kinds.put(1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 2), 101));
    kinds.put(2, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(10, 10), 102));
    Map<String, ParallelMazeRules.Rank> ranks = new java.util.LinkedHashMap<>();
    ranks.put("NORMAL", new ParallelMazeRules.Rank(
        "NORMAL", 10, 80, new ParallelMazeRules.Range(1, 1), 1.0, "Bundle_N", null, Map.of()));
    ranks.put("ELITE", new ParallelMazeRules.Rank(
        "ELITE", 20, 20, new ParallelMazeRules.Range(1, 2), 1.0, "Bundle_E", null, Map.of()));
    ParallelMazeRules rules = new ParallelMazeRules(
        levels, kinds, ranks,
        new ParallelMazeRules.Range(20, 30),
        new ParallelMazeRules.Range(1, 2),
        5.0,
        List.of("BUFF_ATK_UP", "BUFF_CRIT_UP", "BUFF_SPEED_UP"),
        0.5, 1, 1, 50, 20, 500);
    StageReferences.Branch branch = new StageReferences.Branch(
        "MazeCandidate_A", "BossSector", List.of("Sector_A1", "Sector_A2"), Set.of("Excluded_S"));
    return new StageReferences.Maze(
        "ParallelMaze_Stage", 600, 100, List.of(branch), Set.of(1, 2, 10), rules);
  }

  private static Map<Integer, String> makeSampleStageHashMap() {
    Map<Integer, String> map = new java.util.LinkedHashMap<>();
    map.put(10001, "TownA");
    map.put(20001, "NormalDungeon_01");
    map.put(30001, "ParallelMaze_Stage");
    map.put(30002, "MazeCandidate_A");
    return map;
  }

  private static void testPartyParallelMazeAndReconnectLoop() {
    testPartyDynamicStageIdResolution();
    testPartyParallelMazeEntryGate();
    testPartySharedMazeRouteProgression();
    testPartyActiveRunDisconnectGraceAndRejoin();
  }

  private static void testPartyDynamicStageIdResolution() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    StageReferences.Maze maze = makeSampleMazeConfig();
    PartyRuntimeService parties = new PartyRuntimeService(
        sessions, new RoomInviteLobbyService(), st -> true,
        (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        null, makeSampleStageHashMap(), maze, null,
        s -> new PartyRuntimeService.MemberMazeEligibility(100_000L, 10),
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS, System::nanoTime, System::currentTimeMillis);
    Session alice = makeSession(sessions, 1, "Alice", "TownA", "S1", 0f, 0f);
    var created = parties.createParty(alice, "MazeParty", "TownA", 10001, "TownA", 1, 4, "", false);
    int serial = created.party().partySerial();
    check("TownA".equals(created.party().stageId()), "createParty resolved initial TownA stageId");

    var changed = parties.changePartyInfo(alice, serial, "MazeRun", "TownA", 30001, 2, 4, "", false);
    check(changed.status() == PartyModels.Status.OK, "changePartyInfo to valid maze hash ok");
    check("ParallelMaze_Stage".equals(changed.party().stageId()) && changed.party().stageHash() == 30001,
        "changePartyInfo dynamically updated stageId from TownA to ParallelMaze_Stage");

    var unknown = parties.changePartyInfo(alice, serial, "BadStage", "TownA", 99999, 2, 4, "", false);
    check(unknown.status() == PartyModels.Status.INVALID_STATE
        && "UNKNOWN_STAGE_HASH".equals(unknown.message()),
        "changePartyInfo rejected unknown stageHash");
    check("ParallelMaze_Stage".equals(parties.getPartyInfo(serial).stageId()),
        "stageId unchanged after rejected unknown stageHash");

    var toNormal = parties.changePartyInfo(alice, serial, "NormRun", "TownA", 20001, 1, 4, "", false);
    check(toNormal.status() == PartyModels.Status.OK
        && "NormalDungeon_01".equals(toNormal.party().stageId()),
        "changePartyInfo updated stageId to NormalDungeon_01");
    parties.setReady(alice, true);
    var started = parties.startEnterWaiting(alice, 0);
    check(started.status() == PartyModels.Status.OK, "normal dungeon step=0 start ok");
    var runSnap = parties.dungeonSync().snapshot(serial);
    check(runSnap != null && "NormalDungeon_01".equals(runSnap.stageId()),
        "RunSnapshot.stageId matches dynamically resolved NormalDungeon_01");
  }

  private static void testPartyParallelMazeEntryGate() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    Map<Integer, PartyRuntimeService.MemberMazeEligibility> eligMap = new HashMap<>();
    StageReferences.Maze maze = makeSampleMazeConfig();
    PartyRuntimeService parties = new PartyRuntimeService(
        sessions, new RoomInviteLobbyService(), st -> true,
        (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        null, makeSampleStageHashMap(), maze, null,
        s -> eligMap.getOrDefault(s.characterId(), new PartyRuntimeService.MemberMazeEligibility(0L, 0)),
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS, System::nanoTime, System::currentTimeMillis);
    Session alice = makeSession(sessions, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 2, "Bob", "TownA", "S1", 5f, 0f);
    eligMap.put(1, new PartyRuntimeService.MemberMazeEligibility(60_000L, 10));
    eligMap.put(2, new PartyRuntimeService.MemberMazeEligibility(3_000L, 10));

    int serial = parties.createParty(alice, "GateTest", "TownA", 20001, "TownA", 1, 4, "", false)
        .party().partySerial();
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);
    parties.setReady(alice, true);
    parties.setReady(bob, true);
    rx.clear();

    // Non-maze stage with non-zero step must be rejected.
    var nonMazeRes = parties.startEnterWaiting(alice, 1);
    check(nonMazeRes.status() == PartyModels.Status.INVALID_STATE
        && nonMazeRes.message().startsWith("MAZE_ENTRY_DENIED:"),
        "non-maze stage rejected non-zero parallelMazeStep");
    check(!parties.getPartyInfo(serial).enterWaiting(), "enterWaiting stayed false on non-maze rejection");
    List<Packet> nonMazeLeaderPkts = rx.getOrDefault(1, List.of());
    check(nonMazeLeaderPkts.stream()
        .noneMatch(p -> p.opcode() == PartyModels.OP_S2C_START_ENTER_WAITING),
        "leader must NOT receive 0xBF48 on non-maze rejection");
    check(nonMazeLeaderPkts.stream()
        .anyMatch(p -> p.opcode() == PartyModels.OP_S2C_CANCEL_ENTER_WAITING && p.body().length == 0),
        "leader received 0-byte 0x79B2 cancel waiting frame on non-maze step");

    // Switch to parallel maze stage.
    check(parties.changePartyInfo(alice, serial, "MazeGate", "TownA", 30001, 1, 4, "", false)
        .status() == PartyModels.Status.OK, "switched to ParallelMaze_Stage");
    rx.clear();

    // Out-of-bounds / unconfigured step (0, -1, gap step 5) must be rejected.
    check(parties.startEnterWaiting(alice, 0).status() == PartyModels.Status.INVALID_STATE,
        "maze stage rejected step=0");
    check(parties.startEnterWaiting(alice, -1).status() == PartyModels.Status.INVALID_STATE,
        "maze stage rejected negative step");
    check(parties.startEnterWaiting(alice, 5).status() == PartyModels.Status.INVALID_STATE,
        "maze stage rejected unconfigured gap step=5");

    // Step 2 requires DPS 5000: Bob only has 3000 -> rejected with Bob identifier.
    rx.clear();
    var lowDps = parties.startEnterWaiting(alice, 2);
    check(lowDps.status() == PartyModels.Status.INVALID_STATE
        && lowDps.message().contains("Bob") && lowDps.message().contains("combat power"),
        "low DPS member Bob rejected with clear reason: " + lowDps.message());
    check(!parties.getPartyInfo(serial).enterWaiting(), "enterWaiting stayed false on low DPS");
    List<Packet> leaderPkts = rx.getOrDefault(1, List.of());
    check(leaderPkts.stream()
        .noneMatch(p -> p.opcode() == PartyModels.OP_S2C_START_ENTER_WAITING),
        "leader must NOT receive 0xBF48 on low DPS rejection");
    check(!leaderPkts.isEmpty()
        && leaderPkts.get(leaderPkts.size() - 1).opcode() == PartyModels.OP_S2C_CANCEL_ENTER_WAITING
        && leaderPkts.get(leaderPkts.size() - 1).body().length == 0,
        "leader received 0-byte 0x79B2 cancel waiting frame on low DPS");

    // Step 10 requires unlock step 10: Bob has DPS 60000 but maxUnlockedStep=2 -> rejected.
    eligMap.put(2, new PartyRuntimeService.MemberMazeEligibility(60_000L, 2));
    var lockedRes = parties.startEnterWaiting(alice, 10);
    check(lockedRes.status() == PartyModels.Status.INVALID_STATE
        && lockedRes.message().startsWith("MAZE_STEP_LOCKED:Bob:"),
        "locked step member Bob rejected: " + lockedRes.message());
    check(!parties.getPartyInfo(serial).enterWaiting(), "enterWaiting stayed false on locked step");

    // Valid step 2 with both Alice and Bob eligible -> allowed and starts run!
    var okRes = parties.startEnterWaiting(alice, 2);
    check(okRes.status() == PartyModels.Status.OK, "valid maze step=2 allowed for all eligible members");
    var runSnap = parties.dungeonSync().snapshot(serial);
    check(runSnap != null && "ParallelMaze_Stage".equals(runSnap.stageId())
        && runSnap.parallelMazeStep() == 2, "maze dungeon run started with step=2");
  }

  private static void testPartySharedMazeRouteProgression() {
    SessionManager sessions = new SessionManager();
    AtomicLong clockMs = new AtomicLong(1_000_000L);
    StageReferences.Maze maze = makeSampleMazeConfig();
    PartyRuntimeService parties = new PartyRuntimeService(
        sessions, new RoomInviteLobbyService(), st -> true, (peer, pkt) -> {},
        null, makeSampleStageHashMap(), maze, null,
        s -> new PartyRuntimeService.MemberMazeEligibility(60_000L, 10),
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS, System::nanoTime, clockMs::get);
    Session alice = makeSession(sessions, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 2, "Bob", "TownA", "S1", 5f, 0f);
    int serial = parties.createParty(alice, "RouteRun", "TownA", 30001, "TownA", 1, 4, "", false)
        .party().partySerial();
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);
    parties.setReady(alice, true);
    parties.setReady(bob, true);

    List<Integer> advancedIndices = new ArrayList<>();
    PartyDungeonSync ds = parties.dungeonSync();
    ds.setListener(new PartyDungeonSync.DungeonEventListener() {
      @Override public void onMazeStageAdvanced(
          PartyDungeonSync.RunSnapshot run, PartyDungeonSync.MazeRunSnapshot m) {
        advancedIndices.add(m.currentStageIndex());
      }
    });

    check(parties.startEnterWaiting(alice, 2).status() == PartyModels.Status.OK, "maze route start ok");
    var initAlice = ds.getMazeRunSnapshot(serial);
    var initBob = ds.getMazeRunSnapshot(serial);
    check(initAlice != null && initAlice.equals(initBob), "all members read identical MazeRunSnapshot");
    check(initAlice.stageHashByParallelMaze() == 30002,
        "initial stageHashByParallelMaze resolved non-zero candidate hash 30002");
    check(initAlice.confirmedPoints() == 0 && !initAlice.bossUnlocked()
        && !initAlice.selectedBuffs().isEmpty(), "initial route state populated with drawn buffs");

    // Attempting to enter BossSector before openingPoints (100) must be rejected.
    check(ds.advanceMazeStage(serial, "BossSector", 10, clockMs.get() + 5_000L) == null,
        "boss sector rejected before openingPoints reached");

    // Advance stage 1 (+60 points).
    var step1 = ds.advanceMazeStage(serial, null, 60, clockMs.get() + 10_000L);
    check(step1 != null && step1.currentStageIndex() == 1 && step1.confirmedPoints() == 60
        && step1.stageHashByParallelMaze() == 30002 && !step1.bossUnlocked(),
        "stage 1 advanced with non-zero hash and confirmedPoints=60");

    // Advance stage 2 (+50 points -> 110 >= 100 openingPoints -> BossSector unlocked).
    var step2 = ds.advanceMazeStage(serial, null, 50, clockMs.get() + 20_000L);
    check(step2 != null && step2.currentStageIndex() == 2 && step2.confirmedPoints() == 110
        && step2.bossUnlocked() && "BossSector".equals(step2.currentSectorId())
        && step2.candidateNextSectors().equals(List.of("BossSector")),
        "stage 2 unlocked BossSector at confirmedPoints=110");
    check(advancedIndices.equals(List.of(1, 2)), "onMazeStageAdvanced fired for stages 1 and 2");

    // Settle after timeout (700s > 600s limit) -> rewardRate=0.5, latePoints=20 added, RUN_IN_PROGRESS released.
    var settled = ds.settleMazeRun(serial, true, clockMs.get() + 700_000L);
    check(settled != null && settled.completed() && settled.cleared()
        && settled.rewardRate() == 0.5 && settled.confirmedPoints() == 130,
        "settleMazeRun applied original timeoutRate=0.5 and latePoints=20");
    check(!ds.hasActiveRun(serial), "settleMazeRun released RUN_IN_PROGRESS lock");
  }

  private static void testPartyActiveRunDisconnectGraceAndRejoin() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    AtomicLong clockMs = new AtomicLong(2_000_000L);
    AtomicLong clockNs = new AtomicLong(2_000_000_000_000L);
    StageReferences.Maze maze = makeSampleMazeConfig();
    PartyRuntimeService parties = new PartyRuntimeService(
        sessions, new RoomInviteLobbyService(), st -> true,
        (peer, pkt) -> rxOps.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt.opcode()),
        null, makeSampleStageHashMap(), maze, null,
        s -> new PartyRuntimeService.MemberMazeEligibility(60_000L, 10),
        120_000L, clockNs::get, clockMs::get);
    Session alice = makeSession(sessions, 1, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 2, "Bob", "TownA", "S1", 5f, 0f);
    Session carol = makeSession(sessions, 3, "Carol", "TownA", "S1", 8f, 0f);
    Session dave = makeSession(sessions, 4, "Dave", "TownA", "S1", 10f, 0f);
    Session eve = makeSession(sessions, 5, "Eve", "TownA", "S1", 12f, 0f);

    int serial = parties.createParty(alice, "RejoinRun", "TownA", 30001, "TownA", 1, 4, "", true)
        .party().partySerial();
    for (Session s : List.of(bob, carol, dave)) {
      parties.invite(alice, s.account());
      parties.respondInvite(s, 0);
    }
    for (Session s : List.of(alice, bob, carol, dave)) {
      parties.setReady(s, true);
    }
    check(parties.startEnterWaiting(alice, 2).status() == PartyModels.Status.OK,
        "4-player maze run started");
    PartyDungeonSync ds = parties.dungeonSync();
    ds.advanceMazeStage(serial, null, 40, clockMs.get() + 5_000L);
    rxOps.values().forEach(List::clear);

    // Bob disconnects during active run -> enters 120s grace period, slot preserved (4/4).
    bob.revoke();
    parties.onDisconnect(bob);
    var duringGrace = parties.getPartyInfo(serial);
    check(duringGrace != null && duringGrace.members().size() == 4,
        "Bob slot preserved in 4-player party during active-run disconnect grace");
    check(ds.disconnectedMembers(serial).containsKey(2),
        "PartyDungeonSync recorded Bob in disconnectedMembers");
    check(parties.requestJoinParty(eve, "Alice", "").message().equals("RUN_IN_PROGRESS"),
        "outsider Eve still rejected with RUN_IN_PROGRESS during active run");
    check(parties.invite(alice, "Eve").message().equals("RUN_IN_PROGRESS"),
        "leader invite to outsider Eve still rejected with RUN_IN_PROGRESS");

    // 60s later (within 120s TTL), Bob reconnects with new session and rejoins seamlessly.
    clockMs.addAndGet(60_000L);
    clockNs.addAndGet(60_000_000_000L);
    Session bobReconnected = makeSession(sessions, 2, "Bob", "ParallelMaze_Stage", "Sector_A1", 1f, 1f);
    var rejoin = parties.tryRejoinActiveRun(bobReconnected);
    check(rejoin.rejoined() && rejoin.party() != null && rejoin.party().members().size() == 4,
        "Bob rejoined active run within grace TTL");
    check(rejoin.run() != null && rejoin.maze() != null && rejoin.maze().confirmedPoints() == 40,
        "Bob recovered active RunSnapshot and MazeRunSnapshot with confirmedPoints=40");
    check(ds.disconnectedMembers(serial).isEmpty(), "Bob cleared from disconnectedMembers after rejoin");
    check(rxOps.getOrDefault(2, List.of()).contains(PartyModels.OP_S2C_PARTY_INFO_RESULT),
        "Bob received party snapshot on rejoin");

    // Leader Alice disconnects -> stays leader within grace, then expires after 120s -> Bob promoted.
    rxOps.values().forEach(List::clear);
    alice.revoke();
    parties.onDisconnect(alice);
    clockMs.addAndGet(30_000L);
    clockNs.addAndGet(30_000_000_000L);
    var beforeExpiry = parties.getPartyInfo(serial);
    check(beforeExpiry != null && beforeExpiry.members().size() == 4 && beforeExpiry.leaderCharId() == 1,
        "Alice retained slot and leadership within grace period");

    clockMs.addAndGet(95_000L); // Total 125s > 120s grace TTL.
    clockNs.addAndGet(95_000_000_000L);
    var afterExpiry = parties.getPartyInfo(serial);
    check(afterExpiry != null && afterExpiry.members().size() == 3 && afterExpiry.leaderCharId() == 2,
        "expired leader Alice lazily purged and leadership transferred to Bob");
    check(rxOps.getOrDefault(2, List.of()).contains(PartyModels.OP_S2C_LEAVE)
        && rxOps.getOrDefault(2, List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
        "teammates received OP_S2C_LEAVE and OP_S2C_SET_LEADER on leader expiry");
    Session aliceLate = makeSession(sessions, 1, "Alice", "TownA", "S1", 0f, 0f);
    check(!parties.tryRejoinActiveRun(aliceLate).rejoined(),
        "expired Alice cannot rejoin active run after TTL");

    // Remaining members all disconnect -> party and run cleanly dismantled.
    bobReconnected.revoke();
    parties.onDisconnect(bobReconnected);
    carol.revoke();
    parties.onDisconnect(carol);
    dave.revoke();
    parties.onDisconnect(dave);
    check(parties.getPartyInfo(serial) == null && !ds.hasActiveRun(serial),
        "all-disconnected party and active run cleaned up");
  }

  private static void testPartyBoundaryDefectFixes() {
    testDefect1AutoAcceptSuppresses0x860F();
    testDefect2NonLeaderJoinTargetRejected();
    testDefect3AcceptJoinDistinctFailureCodes();
    testDefect4EnterWaitingBlocksJoinsAndDefersBridgeLaunch();
    testDefect5LeaderOfflineReconcileOnAllFourOps();
    testDefect6DungeonSyncCompletedAndSessionGuards();
    testDefect7WireShortPacketsListFiltersAndSilentReplies();
  }

  private static void testDefect1AutoAcceptSuppresses0x860F() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(
        sessions, new RoomInviteLobbyService(), st -> true,
        (peer, pkt) -> rxOps.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt.opcode()));
    Session alice = makeSession(sessions, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 102, "Bob", "TownA", "S1", 5f, 0f);
    parties.createParty(alice, "AutoParty", "TownA", 101, "Stage1", 1, 4, "", true);
    rxOps.values().forEach(List::clear);

    var res = parties.requestJoinParty(bob, "Alice", "");
    check(res.status() == PartyModels.Status.OK && "AUTO_JOINED".equals(res.message()),
        "defect1 autoAccept join succeeds");
    check(joinNotices(rxOps, 101) == 0,
        "defect1 autoAccept must not push 0x860F approval popup to leader");
    check(rxOps.getOrDefault(101, List.of()).contains(PartyModels.OP_S2C_ADD),
        "defect1 leader still receives 0xF224 ADD");
    check(rxOps.getOrDefault(102, List.of()).contains(PartyModels.OP_S2C_PARTY_INFO_RESULT),
        "defect1 joiner receives 0x901F party info");
  }

  private static void testDefect2NonLeaderJoinTargetRejected() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rxPkts = new HashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(
        sessions, new RoomInviteLobbyService(), st -> true,
        (peer, pkt) -> rxPkts.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt));
    Session alice = makeSession(sessions, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 102, "Bob", "TownA", "S1", 5f, 0f);
    Session carol = makeSession(sessions, 103, "Carol", "TownA", "S1", 8f, 0f);
    parties.createParty(alice, "ManualParty", "TownA", 101, "Stage1", 1, 4, "", false);
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);
    rxPkts.values().forEach(List::clear);

    var bad = parties.requestJoinParty(carol, "Bob", "");
    check(bad.status() == PartyModels.Status.INVALID_TARGET && bad.code() == 6
        && "TARGET_NOT_LEADER".equals(bad.message()),
        "defect2 join via ordinary member name rejected, got " + bad);
    check(rxPkts.getOrDefault(101, List.of()).isEmpty() && rxPkts.getOrDefault(102, List.of()).isEmpty(),
        "defect2 neither leader nor member receives 0x860F");
    var carolJoinRes = rxPkts.getOrDefault(103, List.of()).stream()
        .filter(p -> p.opcode() == PartyModels.OP_S2C_JOIN_PARTY_RESULT).toList();
    check(carolJoinRes.size() == 1 && (int) new PacketReader(carolJoinRes.get(0).body()).u32() == 6,
        "defect2 requester receives 0x1C29 with code 6");
  }

  private static void testDefect3AcceptJoinDistinctFailureCodes() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rxPkts = new HashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(
        sessions, new RoomInviteLobbyService(), st -> true,
        (peer, pkt) -> rxPkts.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt));
    Session alice = makeSession(sessions, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 102, "Bob", "TownA", "S1", 5f, 0f);
    Session carol = makeSession(sessions, 103, "Carol", "TownA", "S1", 8f, 0f);
    Session dave = makeSession(sessions, 104, "Dave", "TownA", "S1", 10f, 0f);
    Session eve = makeSession(sessions, 105, "Eve", "TownA", "S1", 12f, 0f);
    parties.createParty(alice, "CapTwo", "TownA", 101, "Stage1", 1, 2, "", false);

    // 1. Active leader decline -> code 1, DECLINED
    check(parties.requestJoinParty(bob, "Alice", "").status() == PartyModels.Status.OK, "defect3 Bob req");
    rxPkts.values().forEach(List::clear);
    var declined = parties.acceptJoinParty(alice, "Bob", false);
    check(declined.status() == PartyModels.Status.OK && declined.code() == 1
        && "DECLINED".equals(declined.message()), "defect3 active decline keeps code=1 DECLINED");

    // 2. Offline applicant -> code 2, OFFLINE
    check(parties.requestJoinParty(carol, "Alice", "").status() == PartyModels.Status.OK, "defect3 Carol req");
    carol.channel().close().syncUninterruptibly();
    rxPkts.values().forEach(List::clear);
    var offline = parties.acceptJoinParty(alice, "Carol", true);
    check(offline.status() == PartyModels.Status.TARGET_OFFLINE && offline.code() == 2
        && "OFFLINE".equals(offline.message()), "defect3 offline applicant returns code=2 OFFLINE, got " + offline);
    var leaderOff = rxPkts.getOrDefault(101, List.of()).stream()
        .filter(p -> p.opcode() == PartyModels.OP_S2C_ACCEPT_JOIN_PARTY_RESULT).toList();
    check(leaderOff.size() == 1 && (int) new PacketReader(leaderOff.get(0).body()).u32() == 2,
        "defect3 leader receives 0x519F(2) on offline applicant");

    // 3. Applicant creates another party -> pending join cleared, returns NO_PENDING_JOIN
    check(parties.requestJoinParty(dave, "Alice", "").status() == PartyModels.Status.OK, "defect3 Dave req");
    parties.createParty(dave, "OtherParty", "TownA", 101, "Stage1", 1, 4, "", false);
    rxPkts.values().forEach(List::clear);
    var inOther = parties.acceptJoinParty(alice, "Dave", true);
    check(inOther.status() == PartyModels.Status.NO_PENDING_JOIN && inOther.code() == 1
        && "NO_PENDING_JOIN".equals(inOther.message()),
        "defect3 pending join cleared when Dave creates another party, got " + inOther);

    // 4. Party became full -> code 4, FULL
    check(parties.requestJoinParty(eve, "Alice", "").status() == PartyModels.Status.OK, "defect3 Eve req");
    check(parties.requestJoinParty(bob, "Alice", "").status() == PartyModels.Status.OK, "defect3 Bob req2");
    check(parties.acceptJoinParty(alice, "Bob", true).code() == 0, "defect3 Bob fills last slot");
    rxPkts.values().forEach(List::clear);
    var full = parties.acceptJoinParty(alice, "Eve", true);
    check(full.status() == PartyModels.Status.PARTY_FULL && full.code() == 4
        && "FULL".equals(full.message()), "defect3 full party returns code=4 FULL, got " + full);
    var eveOnAcc = rxPkts.getOrDefault(105, List.of()).stream()
        .filter(p -> p.opcode() == PartyModels.OP_S2C_ON_ACCEPT_JOIN_PARTY).toList();
    check(eveOnAcc.size() == 1, "defect3 Eve receives 0xC167");
    PacketReader eveR = new PacketReader(eveOnAcc.get(0).body());
    PartyModels.readWString(eveR);
    check((int) eveR.u32() == 4, "defect3 Eve 0xC167 carries code=4");
  }

  private static void testDefect4EnterWaitingBlocksJoinsAndDefersBridgeLaunch() {
    SessionManager sessions = new SessionManager();
    RoomInviteLobbyService rooms = new RoomInviteLobbyService();
    PartyRuntimeService parties =
        new PartyRuntimeService(sessions, rooms, st -> true, (peer, pkt) -> {});
    Session alice = makeSession(sessions, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 102, "Bob", "TownA", "S1", 5f, 0f);
    Session carol = makeSession(sessions, 103, "Carol", "TownA", "S1", 8f, 0f);
    Session dave = makeSession(sessions, 104, "Dave", "TownA", "S1", 10f, 0f);
    Session eve = makeSession(sessions, 105, "Eve", "TownA", "S1", 12f, 0f);
    var created = parties.createParty(alice, "WaitGuard", "TownA", 101, "Stage1", 1, 4, "", false);
    int partySerial = created.party().partySerial();
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);
    // Prepare pending invite for Carol and pending join request for Dave before enterWaiting.
    check(parties.invite(alice, "Carol").status() == PartyModels.Status.OK, "defect4 invite Carol");
    check(parties.requestJoinParty(dave, "Alice", "").status() == PartyModels.Status.OK, "defect4 Dave req");

    parties.setReady(alice, true);
    var waitRes = parties.startEnterWaiting(alice, 1);
    check(waitRes.status() == PartyModels.Status.NOT_READY, "defect4 enters waiting while Bob unready");
    var roomBeforeReady = rooms.act(101, "/room status", st -> true, System.nanoTime());
    check("STATUS".equals(roomBeforeReady.status())
        && roomBeforeReady.seats().stream().anyMatch(s -> !s.ready()),
        "defect4 room stays unready and not launched early");

    var invRes = parties.respondInvite(carol, 0);
    check(invRes.status() == PartyModels.Status.INVALID_STATE && "ENTER_WAITING".equals(invRes.message()),
        "defect4 respondInvite blocked during enterWaiting, got " + invRes);
    var reqRes = parties.requestJoinParty(eve, "Alice", "");
    check(reqRes.status() == PartyModels.Status.INVALID_STATE && "ENTER_WAITING".equals(reqRes.message()),
        "defect4 requestJoin blocked during enterWaiting, got " + reqRes);
    var accRes = parties.acceptJoinParty(alice, "Dave", true);
    check(accRes.status() == PartyModels.Status.INVALID_STATE && "ENTER_WAITING".equals(accRes.message()),
        "defect4 acceptJoin blocked during enterWaiting, got " + accRes);
    check(parties.memberIdsOf(101).equals(Set.of(101, 102)),
        "defect4 party membership unchanged during enterWaiting");

    // Now Bob becomes ready -> completes enterWaiting and triggers dungeon run + bridgeLaunchRoom.
    parties.setReady(bob, true);
    check(parties.dungeonSync().hasActiveRun(partySerial),
        "defect4 dungeon run started once all members ready");
  }

  private static void testDefect5LeaderOfflineReconcileOnAllFourOps() {
    // 1. acceptJoin with offline leader
    {
      SessionManager sm = new SessionManager();
      Map<Integer, List<Integer>> rx = new HashMap<>();
      PartyRuntimeService svc = new PartyRuntimeService(sm, new RoomInviteLobbyService(), st -> true,
          (p, pk) -> rx.computeIfAbsent(p.characterId(), k -> new ArrayList<>()).add(pk.opcode()));
      Session alice = makeSession(sm, 101, "Alice", "TownA", "S1", 0f, 0f);
      Session bob = makeSession(sm, 102, "Bob", "TownA", "S1", 5f, 0f);
      Session carol = makeSession(sm, 103, "Carol", "TownA", "S1", 8f, 0f);
      svc.createParty(alice, "R1", "TownA", 101, "Stage1", 1, 4, "", false);
      svc.invite(alice, "Bob");
      svc.respondInvite(bob, 0);
      svc.requestJoinParty(carol, "Alice", "");
      alice.channel().close().syncUninterruptibly();
      rx.values().forEach(List::clear);
      var res = svc.acceptJoinParty(bob, "Carol", true);
      check(res.status() == PartyModels.Status.OK && res.code() == 0
          && svc.memberIdsOf(102).equals(Set.of(102, 103)),
          "defect5 acceptJoin reconciles offline leader and admits Carol, got " + res);
      check(rx.getOrDefault(102, List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
          "defect5 acceptJoin broadcasts 0x3DD6 SET_LEADER");
    }
    // 2. setLootRule with offline leader
    {
      SessionManager sm = new SessionManager();
      Map<Integer, List<Integer>> rx = new HashMap<>();
      PartyRuntimeService svc = new PartyRuntimeService(sm, new RoomInviteLobbyService(), st -> true,
          (p, pk) -> rx.computeIfAbsent(p.characterId(), k -> new ArrayList<>()).add(pk.opcode()));
      Session alice = makeSession(sm, 101, "Alice", "TownA", "S1", 0f, 0f);
      Session bob = makeSession(sm, 102, "Bob", "TownA", "S1", 5f, 0f);
      svc.createParty(alice, "R2", "TownA", 101, "Stage1", 1, 4, "", false);
      svc.invite(alice, "Bob");
      svc.respondInvite(bob, 0);
      alice.channel().close().syncUninterruptibly();
      rx.values().forEach(List::clear);
      var res = svc.setLootRule(bob, LootRule.LEADER_MASTER);
      check(res.status() == PartyModels.Status.OK && res.party().lootRule() == LootRule.LEADER_MASTER,
          "defect5 setLootRule reconciles offline leader and updates rule, got " + res);
      check(rx.getOrDefault(102, List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
          "defect5 setLootRule broadcasts 0x3DD6 SET_LEADER");
    }
    // 3. cancelEnterWaiting with offline leader (sole surviving member takes over and cancels)
    {
      SessionManager sm = new SessionManager();
      Map<Integer, List<Integer>> rx = new HashMap<>();
      PartyRuntimeService svc = new PartyRuntimeService(sm, new RoomInviteLobbyService(), st -> true,
          (p, pk) -> rx.computeIfAbsent(p.characterId(), k -> new ArrayList<>()).add(pk.opcode()));
      Session alice = makeSession(sm, 101, "Alice", "TownA", "S1", 0f, 0f);
      Session bob = makeSession(sm, 102, "Bob", "TownA", "S1", 5f, 0f);
      svc.createParty(alice, "R3", "TownA", 101, "Stage1", 1, 4, "", false);
      svc.invite(alice, "Bob");
      svc.respondInvite(bob, 0);
      svc.setReady(alice, true);
      svc.startEnterWaiting(alice, 1);
      alice.channel().close().syncUninterruptibly();
      rx.values().forEach(List::clear);
      var res = svc.cancelEnterWaiting(bob);
      check(res.status() == PartyModels.Status.OK && !res.party().enterWaiting()
          && res.party().leaderCharId() == 102,
          "defect5 cancelEnterWaiting reconciles offline leader and cancels waiting, got " + res);
      check(rx.getOrDefault(102, List.of()).contains(PartyModels.OP_S2C_SET_LEADER)
          && rx.getOrDefault(102, List.of()).contains(PartyModels.OP_S2C_CANCEL_ENTER_WAITING),
          "defect5 cancelEnterWaiting broadcasts SET_LEADER and CANCEL_ENTER_WAITING");
    }
    // 4. disbandParty with offline leader (sole surviving member takes over and disbands)
    {
      SessionManager sm = new SessionManager();
      Map<Integer, List<Integer>> rx = new HashMap<>();
      PartyRuntimeService svc = new PartyRuntimeService(sm, new RoomInviteLobbyService(), st -> true,
          (p, pk) -> rx.computeIfAbsent(p.characterId(), k -> new ArrayList<>()).add(pk.opcode()));
      Session alice = makeSession(sm, 101, "Alice", "TownA", "S1", 0f, 0f);
      Session bob = makeSession(sm, 102, "Bob", "TownA", "S1", 5f, 0f);
      var created = svc.createParty(alice, "R4", "TownA", 101, "Stage1", 1, 4, "", false);
      svc.invite(alice, "Bob");
      svc.respondInvite(bob, 0);
      alice.channel().close().syncUninterruptibly();
      rx.values().forEach(List::clear);
      var res = svc.disbandParty(bob);
      check(res.status() == PartyModels.Status.OK
          && svc.getPartyInfo(created.party().partySerial()) == null,
          "defect5 disbandParty reconciles offline leader and disbands party, got " + res);
      check(rx.getOrDefault(102, List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
          "defect5 disbandParty broadcasts 0x3DD6 SET_LEADER");
    }
  }

  private static void testDefect6DungeonSyncCompletedAndSessionGuards() {
    SessionManager sm = new SessionManager();
    PartyRuntimeService parties =
        new PartyRuntimeService(sm, new RoomInviteLobbyService(), st -> true, (p, pk) -> {});
    Session alice = makeSession(sm, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sm, 102, "Bob", "TownA", "S1", 5f, 0f);
    Session carol = makeSession(sm, 103, "Carol", "TownA", "S1", 8f, 0f);
    var created = parties.createParty(alice, "SyncGuard", "TownA", 101, "Stage1", 1, 4, "", true);
    int serial = created.party().partySerial();
    parties.requestJoinParty(bob, "Alice", "");
    parties.requestJoinParty(carol, "Alice", "");
    parties.setReady(alice, true);
    parties.setReady(bob, true);
    parties.setReady(carol, true);
    parties.startEnterWaiting(alice, 1);

    PartyDungeonSync ds = parties.dungeonSync();
    // Invalid killerCharId (not in party) rejected
    check(ds.assignDrop(serial, "drop-bad-killer", "Sword", 1, 999) == null,
        "defect6 assignDrop rejects non-member killerCharId");
    check(ds.assignDrop(serial, "drop-ok", "Sword", 1, 101) != null,
        "defect6 assignDrop accepts valid member killerCharId");

    // Completed run rejects syncMemberVitals and assignDrop
    check(ds.completeRun(serial).completed(), "defect6 run completed");
    check(ds.syncMemberVitals(serial, 101, 500L, 1000L, 100, 500) == null,
        "defect6 syncMemberVitals returns null after run completed");
    check(ds.assignDrop(serial, "drop-after-complete", "Potion", 1, 101) == null,
        "defect6 assignDrop returns null after run completed");

    // sendToPeers safely ignores null channel and revoked sessions without NPE
    Session nullChPeer = new Session("s-null", null, Stage.GAME);
    nullChPeer.account("NullCh");
    nullChPeer.characterId(104);
    sm.add(nullChPeer);
    carol.revoke();
    var pSnap = parties.getPartyInfo(serial);
    List<Integer> delivered = new ArrayList<>();
    int sent = ds.broadcastMemberPosition(sm, pSnap, alice, 1f, 2f, 3f,
        (peer, pkt) -> delivered.add(peer.characterId()));
    check(sent == 1 && delivered.equals(List.of(102)),
        "defect6 sendToPeers skips null-channel and revoked sessions, delivered=" + delivered);
  }

  private static void testDefect7WireShortPacketsListFiltersAndSilentReplies() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rxPkts = new HashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(
        sm, new RoomInviteLobbyService(), st -> true,
        (peer, pkt) -> rxPkts.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt));
    Session alice = makeSession(sm, 101, "Alice", "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sm, 102, "Bob", "TownA", "S1", 5f, 0f);
    Session carol = makeSession(sm, 103, "Carol", "TownA", "S1", 8f, 0f);
    Session dave = makeSession(sm, 104, "Dave", "TownA", "S1", 10f, 0f);
    Session viewer = makeSession(sm, 105, "Viewer", "TownA", "S1", 12f, 0f);

    // 1. Truncated/malformed short packets must not throw and must emit failure S2C replies.
    check(parties.handle(alice, new Packet(PartyModels.OP_C2S_REQUEST_CREATE_PARTY, new byte[] {1, 0})),
        "defect7 short create packet handled safely");
    check(parties.handle(alice, new Packet(PartyModels.OP_C2S_REQUEST_CHANGE_PARTY_INFO, new byte[] {1, 2})),
        "defect7 short changeInfo packet handled safely");
    check(parties.handle(alice, new Packet(PartyModels.OP_C2S_REQUEST_JOIN_PARTY, new byte[] {5, 0, 65})),
        "defect7 short join packet handled safely");
    check(parties.handle(alice, new Packet(PartyModels.OP_C2S_ACCEPT_JOIN_PARTY, new byte[] {0, 0})),
        "defect7 short acceptJoin packet handled safely");
    var aliceOps = rxPkts.getOrDefault(101, List.of()).stream().map(Packet::opcode).toList();
    check(aliceOps.contains(PartyModels.OP_S2C_CREATE_PARTY_RESULT)
        && aliceOps.contains(PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT)
        && aliceOps.contains(PartyModels.OP_S2C_JOIN_PARTY_RESULT)
        && aliceOps.contains(PartyModels.OP_S2C_ACCEPT_JOIN_PARTY_RESULT),
        "defect7 all 4 malformed packets emitted failure S2C replies");

    // 2. invite & respondInvite silent failure paths now emit non-zero S2C error replies.
    rxPkts.values().forEach(List::clear);
    var invNotInParty = parties.invite(alice, "Bob");
    check(invNotInParty.status() == PartyModels.Status.NOT_IN_PARTY, "defect7 invite not in party");
    var invOffline = parties.invite(alice, "NobodyOnline");
    check(invOffline.status() == PartyModels.Status.TARGET_OFFLINE, "defect7 invite target offline");
    var invReplies = rxPkts.getOrDefault(101, List.of()).stream()
        .filter(p -> p.opcode() == PartyModels.OP_S2C_INVITE)
        .map(p -> (int) new PacketReader(p.body()).u32()).toList();
    check(invReplies.equals(List.of(1, 2)),
        "defect7 invite failure paths emit 0xE1DD with codes [1, 2], got " + invReplies);

    var noPending = parties.respondInvite(bob, 0);
    check(noPending.status() == PartyModels.Status.NO_PENDING_INVITE, "defect7 respondInvite no pending");
    check(decodeAcceptResults(rxPkts.getOrDefault(102, List.of())).equals(List.of(1)),
        "defect7 respondInvite missing invite emits 0x16FD(1)");

    // 3. Party list filters: exclude full & RUN_IN_PROGRESS, and honor onlyUnlocked, keyword, difficulty.
    var pOpen = parties.createParty(alice, "DragonFarm", "TownA", 101, "Stage1", 3, 4, "", true);
    var pLocked = parties.createParty(bob, "DragonVIP", "TownA", 101, "Stage1", 2, 4, "secret", false);
    var pFull = parties.createParty(carol, "FullParty", "TownA", 101, "Stage1", 3, 2, "", true);
    parties.requestJoinParty(dave, "Carol", "");
    // Start active run on pLocked to test RUN_IN_PROGRESS exclusion too, using a 4th party for locked check.
    Session frank = makeSession(sm, 106, "Frank", "TownA", "S1", 14f, 0f);
    var pRunning = parties.createParty(frank, "RunningParty", "TownA", 101, "Stage1", 3, 4, "", true);
    parties.setReady(frank, true);
    parties.startEnterWaiting(frank, 1);

    // Default all-zero filter excludes full (pFull) and running (pRunning), keeps pOpen and pLocked.
    var defaultList = parties.listParties("TownA", 101, false, "", 0, 0, 10);
    check(defaultList.size() == 2
        && defaultList.stream().anyMatch(p -> p.partySerial() == pOpen.party().partySerial())
        && defaultList.stream().anyMatch(p -> p.partySerial() == pLocked.party().partySerial()),
        "defect7 default list excludes full and active-run parties, got " + defaultList.size());

    // Wire 0xC01A with onlyUnlocked=1, keyword="dragon", difficulty=3 -> only pOpen matches.
    rxPkts.values().forEach(List::clear);
    PacketWriter listW = new PacketWriter().u32(10).u32(0).u8(1);
    PartyModels.writeWString(listW, "dragon");
    listW.u32(3);
    PartyModels.writeWString(listW, "TownA");
    listW.u32(101);
    check(parties.handle(viewer, new Packet(PartyModels.OP_C2S_REQUEST_PARTY_INFO_LIST, listW.toByteArray())),
        "defect7 filtered 0xC01A handled");
    var listResPkts = rxPkts.getOrDefault(105, List.of()).stream()
        .filter(p -> p.opcode() == PartyModels.OP_S2C_PARTY_INFO_LIST_RESULT).toList();
    check(listResPkts.size() == 1, "defect7 viewer received 0x1691");
    PacketReader lr = new PacketReader(listResPkts.get(0).body());
    lr.u16();
    lr.u16();
    int pageCount = (int) lr.u32();
    check(pageCount == 1 && pFull.party().members().size() == 1 && pRunning.status() == PartyModels.Status.OK,
        "defect7 filtered 0xC01A returned exactly 1 matching party, got " + pageCount);
  }

  private static void testPartyEntryReconnectAndDropGuards() {
    testCrossStageAndInDungeonEntryGuards();
    testReconnectKeepAliveRefreshesMemberAndEvictsFromRun();
    testOutsiderKillerAndCompletedRunDropGuards();
    testRevokedAndNullChannelBroadcastFiltering();
  }

  private static void testCrossStageAndInDungeonEntryGuards() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    PartyRuntimeService parties =
        new PartyRuntimeService(sessions, new RoomInviteLobbyService(), st -> true, (peer, pkt) ->
            rxOps.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt.opcode()));
    Session alice = makeSession(sessions, 1, "Alice", "Town_Alpha", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 2, "Bob", "Dungeon_FarAway", "S1", 5f, 0f);
    int partySerial = parties.createParty(alice, "CrossStage", "Town_Alpha", 101, "Dungeon_Stage1",
        1, 4, "", false).party().partySerial();
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);
    rxOps.values().forEach(List::clear);

    var crossStart = parties.startEnterWaiting(alice, 1);
    check(crossStart.status() == PartyModels.Status.INVALID_STATE && crossStart.code() == 9
        && "STAGE_MISMATCH".equals(crossStart.message()),
        "cross-stage startEnterWaiting rejected with STAGE_MISMATCH, got " + crossStart);
    check(!parties.getPartyInfo(partySerial).enterWaiting()
        && parties.dungeonSync().snapshot(partySerial) == null
        && rxOps.values().stream().allMatch(List::isEmpty),
        "cross-stage startEnterWaiting does not enter waiting, start run, or broadcast");

    bob.currentStage("Town_Alpha");
    bob.dungeonRunId("other-active-run");
    var inRunStart = parties.startEnterWaiting(alice, 1);
    check(inRunStart.status() == PartyModels.Status.INVALID_STATE
        && "STAGE_MISMATCH".equals(inRunStart.message()),
        "member with active dungeonRunId rejected by startEnterWaiting");
    bob.dungeonRunId(null);

    check(parties.startEnterWaiting(alice, 1).status() == PartyModels.Status.NOT_READY,
        "same-stage town startEnterWaiting enters waiting");
    rxOps.values().forEach(List::clear);
    bob.currentStage("Dungeon_FarAway");
    var remoteReady = parties.setReady(bob, true);
    check(remoteReady.status() == PartyModels.Status.INVALID_STATE && remoteReady.code() == 9
        && "STAGE_MISMATCH".equals(remoteReady.message()),
        "remote member setReady(true) during enterWaiting rejected with STAGE_MISMATCH");
    check(!findMemberSnap(parties.getPartyInfo(partySerial), 2).ready()
        && rxOps.values().stream().allMatch(List::isEmpty),
        "rejected remote setReady does not mutate ready or broadcast");

    // 3-member drift: Bob moves away after marking ready, Carol readies -> completion cancelled.
    var f = makeThreeMemberParty();
    f.parties().setReady(f.alice(), true);
    f.parties().setReady(f.bob(), true);
    check(f.parties().startEnterWaiting(f.alice(), 1).status() == PartyModels.Status.NOT_READY,
        "3-member waiting started");
    f.rxOps().values().forEach(List::clear);
    f.bob().currentStage("Dungeon_FarAway");
    f.parties().setReady(f.carol(), true);
    check(f.parties().dungeonSync().snapshot(f.partySerial()) == null,
        "mid-waiting stage drift prevents dungeon run registration");
    checkWaitingReset(f.parties(), f.partySerial(), "mid-waiting stage drift");
    check(cancelWaitingNotices(f.rxOps(), 1) == 1,
        "mid-waiting stage drift broadcasts 0x79B2 cancel waiting");
  }

  private static void testReconnectKeepAliveRefreshesMemberAndEvictsFromRun() {
    SessionManager sessions = new SessionManager();
    PartyRuntimeService parties = new PartyRuntimeService(
        sessions, new RoomInviteLobbyService(), st -> true, (peer, pkt) -> {});
    Session alice = makeSession(sessions, 1, "Alice", "Town_Alpha", "S1", 0f, 0f);
    Session bobOld = makeSession(sessions, 2, "Bob", "Town_Alpha", "S1", 5f, 0f);
    int partySerial = parties.createParty(alice, "ReconRun", "Town_Alpha", 101, "Dungeon_Stage1",
        1, 4, "", false).party().partySerial();
    parties.invite(alice, "Bob");
    parties.respondInvite(bobOld, 0);
    parties.setLootRule(alice, LootRule.ROUND_ROBIN);
    parties.setReady(alice, true);
    parties.setReady(bobOld, true);
    check(parties.startEnterWaiting(alice, 1).status() == PartyModels.Status.OK,
        "reconnect test run started");

    PartyDungeonSync ds = parties.dungeonSync();
    var run = ds.snapshot(partySerial);
    check(run != null && run.memberVitals().containsKey(2), "Bob initially in active run");
    alice.currentStage("Dungeon_Stage1");
    alice.dungeonRunId(run.runId());
    bobOld.currentStage("Dungeon_Stage1");
    bobOld.dungeonRunId(run.runId());

    Session bobNew = makeSession(sessions, 2, "Bob", "Town_Alpha", "S1", 0f, 0f);
    bobNew.playerSerial(9999);
    bobOld.revoke();
    parties.onDisconnect(bobOld);

    var snapAfter = parties.getPartyInfo(partySerial);
    check(snapAfter != null && parties.memberIdsOf(1).equals(Set.of(1, 2)),
        "Bob kept in party on reconnect");
    var bobSnap = findMemberSnap(snapAfter, 2);
    check(bobSnap.actorSerial() == 9999 && "Town_Alpha".equals(bobSnap.villageId())
        && !bobSnap.ready() && !bobSnap.inWarpGate(),
        "reconnected Bob actorSerial/villageId refreshed and ready/warp reset");
    check(!ds.snapshot(partySerial).memberVitals().containsKey(2),
        "reconnected town Bob evicted from active dungeon run");
    check(ds.assignDrop(partySerial, "recon-bob-kill", "Ring", 1, 2) == null,
        "evicted Bob cannot trigger assignDrop");
    var d1 = ds.assignDrop(partySerial, "recon-a1", "Gem1", 1, 1);
    var d2 = ds.assignDrop(partySerial, "recon-a2", "Gem2", 1, 1);
    check(d1 != null && d1.ownerCharId() == 1 && d2 != null && d2.ownerCharId() == 1,
        "only remaining dungeon member Alice receives drops after Bob reconnects to town");
  }

  private static void testOutsiderKillerAndCompletedRunDropGuards() {
    var f = makeThreeMemberParty();
    f.parties().setLootRule(f.alice(), LootRule.ROUND_ROBIN);
    f.parties().setReady(f.alice(), true);
    f.parties().setReady(f.bob(), true);
    f.parties().setReady(f.carol(), true);
    check(f.parties().startEnterWaiting(f.alice(), 1).status() == PartyModels.Status.OK,
        "drop guard run started");
    PartyDungeonSync ds = f.parties().dungeonSync();
    AtomicInteger dropCallbacks = new AtomicInteger();
    ds.setListener(new PartyDungeonSync.DungeonEventListener() {
      @Override public void onDropAssigned(
          PartyDungeonSync.RunSnapshot run, PartyDungeonSync.DropAssignment drop) {
        dropCallbacks.incrementAndGet();
      }
    });

    check(ds.assignDrop(f.partySerial(), "outsider-1", "Relic", 1, 999) == null,
        "outsider killerCharId=999 rejected by assignDrop");
    check(dropCallbacks.get() == 0 && ds.snapshot(f.partySerial()).drops().isEmpty(),
        "outsider killer did not record drop or fire onDropAssigned");

    var valid = ds.assignDrop(f.partySerial(), "valid-1", "Sword", 1, 1);
    var outsiderDup = ds.assignDrop(f.partySerial(), "valid-1", "Sword", 1, 999);
    var memberDup = ds.assignDrop(f.partySerial(), "valid-1", "Sword", 1, 2);
    check(valid != null && valid.ownerCharId() == 1 && outsiderDup == null
        && memberDup != null && memberDup.equals(valid)
        && dropCallbacks.get() == 1, "active run valid drop and idempotent lookup preserved");

    check(ds.completeRun(f.partySerial()).completed(), "run completed");
    check(f.parties().kick(f.alice(), "Bob").status() == PartyModels.Status.OK, "Bob kicked");
    check(ds.assignDrop(f.partySerial(), "post-complete-1", "Crown", 1, 1) == null,
        "completed run rejects new drop from remaining leader");
    check(ds.assignDrop(f.partySerial(), "post-complete-2", "Crown", 1, 2) == null,
        "completed run rejects new drop from kicked Bob");
    check(dropCallbacks.get() == 1 && ds.snapshot(f.partySerial()).drops().size() == 1,
        "completed run neither records new drops nor fires onDropAssigned");
  }

  private static void testRevokedAndNullChannelBroadcastFiltering() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    BiConsumer<Session, Packet> sink = (peer, pkt) ->
        rxOps.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt.opcode());
    PartyRuntimeService parties =
        new PartyRuntimeService(sessions, new RoomInviteLobbyService(), st -> true, sink);
    Session alice = makeSession(sessions, 1, "Alice", "Town_Alpha", "S1", 0f, 0f);
    Session bob = makeSession(sessions, 2, "Bob", "Town_Alpha", "S1", 5f, 0f);
    Session carol = makeSession(sessions, 3, "Carol", "Town_Alpha", "S1", 8f, 0f);
    int partySerial = parties.createParty(alice, "BcastFilter", "Town_Alpha", 101, "Town_Alpha",
        1, 4, "", false).party().partySerial();
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);
    parties.invite(alice, "Carol");
    parties.respondInvite(carol, 0);

    Session nullChanDave = new Session("s-null-4", null, Stage.GAME);
    nullChanDave.account("Dave");
    nullChanDave.characterId(4);
    sessions.add(nullChanDave);

    bob.revoke();
    rxOps.values().forEach(List::clear);
    var pSnap = parties.getPartyInfo(partySerial);
    PartyDungeonSync ds = parties.dungeonSync();
    check(ds.broadcastMemberPosition(sessions, pSnap, alice, 1f, 2f, 3f, sink) == 1,
        "broadcastMemberPosition skips revoked Bob and null-channel peer");
    check(ds.broadcastMemberVillage(sessions, pSnap, alice, "Town_Alpha", sink) == 1,
        "broadcastMemberVillage skips revoked Bob and null-channel peer");
    check(!rxOps.containsKey(2) || rxOps.get(2).isEmpty(), "revoked Bob received no sync frames");
    check(rxOps.get(3).contains(PartyModels.OP_S2C_MEMBER_SYNC_POSITION)
        && rxOps.get(3).contains(PartyModels.OP_S2C_MEMBER_CHANGE_VILLAGE),
        "active Carol received both sync frames");
  }
}
