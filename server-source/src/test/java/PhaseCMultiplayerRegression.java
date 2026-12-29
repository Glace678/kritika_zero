// 【模块职责】回归验证 Phase C1：多频道聊天与喇叭、PartySystem 17 op 与组队副本同步、城镇 AOI/移动广播。
// 【上游入口与下游输出】使用临时 SQLite 库与 4 个 EmbeddedChannel 模拟多人会话；不接触真实存档。
// 【线程模型与不变量】主线程同步推进 EmbeddedChannel 任务与断言；结束时清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增协议用例须核对真实 wire 编解码回读，不得跳过 17/17 覆盖断言。

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.economy.ChatSync;
import org.jfzr.economy.ChatSync.Channel;
import org.jfzr.economy.ChatSync.ChatRequest;
import org.jfzr.economy.ChatSync.Status;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.game.GameContext;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.net.aoi.VillagePositionStream.ActionSync;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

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
          + "color_head INTEGER, color_upper INTEGER, color_lower INTEGER, color_hand INTEGER, color_foot INTEGER, color_face INTEGER, color_eye INTEGER)");
      st.execute("CREATE TABLE guild_member(guild_id INTEGER, character_id INTEGER)");
      for (int i = 1; i <= 4; i++) {
        String name = List.of("Alice", "Bob", "Carol", "Dave").get(i - 1);
        st.executeUpdate("INSERT INTO account(id,login,password_hash,publisher) VALUES(" + i + ",'" + name + "','h','t')");
        st.executeUpdate("INSERT INTO game_character VALUES(" + i + "," + i + ",0,'" + name + "',1,20,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0)");
      }
      st.executeUpdate("INSERT INTO guild_member VALUES(99,1),(99,3)");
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
      System.out.println("PASS 17 owned party operations, dungeon sync, leader notice and directory pages");
      return;
    }
    Path tmpDir = Files.createTempDirectory("jfzr-phase-c1-");
    Path dbPath = tmpDir.resolve("test.db");
    try (Database db = new Database(dbPath.toString())) {
      initDb(db);
      testChatChannelsAndGuards(db);
      testChatAccountRateLimitAndLruAntiDos(db, tmpDir);
      testParty17OpcodesAndDungeonSync();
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

    List<Packet> worldPackets = new ArrayList<>();
    Packet megaPkt = ChatSync.encodeUseMegaphone(1, 0, "LFG Boss!", "gold");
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
      st.executeUpdate("INSERT INTO game_character VALUES(101,1,1,'AliceAlt',1,20,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0)");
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

  private static void testParty17OpcodesAndDungeonSync() {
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
    var result = parties.requestJoinParty(applicant, "Bob", "pw");
    check(result.code() == 0, "member reference did not resolve an existing party");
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
    sendParty(parties, seen, leader, PartyModels.OP_C2S_CHANGE_ENTER_WAITING_STATE, new PacketWriter()
        .u8(1));
    sendParty(parties, seen, member, PartyModels.OP_C2S_CHANGE_ENTER_WAITING_STATE, new PacketWriter()
        .u8(1));
    sendParty(parties, seen, applicant, PartyModels.OP_C2S_CHANGE_ENTER_WAITING_STATE, new PacketWriter()
        .u8(1));
    sendParty(parties, seen, leader, PartyModels.OP_C2S_CANCEL_ENTER_WAITING, new PacketWriter());
    check(rxOps.get(2).contains(PartyModels.OP_S2C_CANCEL_ENTER_WAITING), "0x79B2 sent");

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
    check(guest.characterId() == 4, "Dave present");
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
}
