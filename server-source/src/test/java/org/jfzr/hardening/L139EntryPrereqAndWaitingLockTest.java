// 【模块职责】验证组队等待态修改锁定、全员等级/许可/疲劳/门票双阶段门禁、离线成员迷宫拦截及生产迷宫解锁步数读取。
// 【上游入口与下游输出】独立 main 入口驱动 PartyRuntimeService（含测试注入与真实 GameContext）；断言状态码、快照与 S2C 广播帧。
// 【线程模型与不变量】单线程确定性回归，使用临时 SQLite 数据库并在结束时清理，不修改任何外部资产。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 build.py 后以 javac 编译本文件并执行 java org.jfzr.hardening.L139EntryPrereqAndWaitingLockTest。

package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.game.GameContext;
import org.jfzr.party.PartyMazeProgressStore;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.party.PartyRuntimeService.EntryPrereqResult;
import org.jfzr.party.PartyRuntimeService.MemberMazeEligibility;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageReferences;

public final class L139EntryPrereqAndWaitingLockTest {
  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static Session makeSession(SessionManager sm, int charId, String name, String stage) {
    var ch = new EmbeddedChannel();
    var s = new Session("s-" + charId, ch, Stage.GAME);
    s.account(name);
    s.characterId(charId);
    s.playerSerial(1000 + charId);
    s.villageEntry(true);
    s.currentStage(stage);
    s.combatSector("S1");
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(new RoleBusinessFrames.Scene(
        1000 + charId, 1, 1, "town", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  private static void dropSession(SessionManager sm, Session s) {
    s.channel().close().syncUninterruptibly();
    sm.remove(s);
  }

  private static StageReferences.Maze makeSampleMaze() {
    Map<Integer, ParallelMazeRules.Step> steps = Map.of(
        1, new ParallelMazeRules.Step(70, 1000, "B1", 1000L, 0L, Map.of(), Map.of()),
        2, new ParallelMazeRules.Step(70, 2000, "B2", 5000L, 0L, Map.of(), Map.of()),
        10, new ParallelMazeRules.Step(70, 5000, "B10", 50_000L, 0L, Map.of(), Map.of()));
    Map<Integer, ParallelMazeRules.Kind> kinds = Map.of(
        1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 10), 1));
    Map<String, ParallelMazeRules.Rank> ranks = Map.of(
        "NORMAL", new ParallelMazeRules.Rank(
            "NORMAL", 1, 10, new ParallelMazeRules.Range(0, 1), 0.0, "Bundle", null, Map.of()));
    ParallelMazeRules rules = new ParallelMazeRules(
        steps, kinds, ranks,
        new ParallelMazeRules.Range(1, 2), new ParallelMazeRules.Range(1, 1),
        5.0, List.of(), 0.5, 1, 1, 10, 5, 100);
    StageReferences.Branch branch = new StageReferences.Branch(
        "MazeSource", "BossSec", List.of("SecA", "SecB"), Set.of());
    return new StageReferences.Maze(
        "ParallelMaze_Stage", 180, 100, List.of(branch), Set.of(1, 2, 10), rules);
  }

  private static void testChangePartyInfoBlockedDuringEnterWaiting() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    Map<Integer, String> stageMap = Map.of(1001, "NoviceStage", 9999, "EndgameRaid");
    PartyRuntimeService parties = new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        null,
        stageMap,
        null,
        null,
        null,
        null,
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
        clockNs::get,
        () -> clockNs.get() / 1_000_000L,
        null,
        null,
        false);

    Session alice = makeSession(sm, 1, "Alice", "TownA");
    Session bob = makeSession(sm, 2, "Bob", "TownA");
    var created = parties.createParty(alice, "Novice", "TownA", 1001, "NoviceStage", 1, 4, "", false);
    check(created.status() == Status.OK, "create party ok");
    int serial = created.party().partySerial();
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob joined");

    var waiting = parties.startEnterWaiting(alice, 0);
    check(waiting.status() == Status.NOT_READY && waiting.party().enterWaiting(), "enterWaiting active");
    rx.values().forEach(List::clear);

    var swap = parties.changePartyInfo(alice, serial, "TrapRaid", "TownA", 9999, 4, 2, "pw", true);
    check(swap.status() == Status.INVALID_STATE
        && swap.code() == 9
        && "ENTER_WAITING".equals(swap.message()),
        "changePartyInfo must be rejected during enterWaiting, got: " + swap);

    var snap = parties.getPartyInfo(serial);
    check(snap.enterWaiting(), "enterWaiting must remain true");
    check(snap.stageHash() == 1001 && "NoviceStage".equals(snap.stageId()),
        "stageHash and stageId must remain unchanged");
    check(snap.difficulty() == 1 && snap.maxMemberCount() == 4 && "Novice".equals(snap.title()),
        "difficulty, maxMemberCount, and title must remain unchanged");

    List<Packet> alicePkts = rx.getOrDefault(1, List.of());
    check(alicePkts.size() == 1 && alicePkts.get(0).opcode() == PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT,
        "leader must receive OP_S2C_CHANGE_PARTY_INFO_RESULT rejection");
    PacketReader reader = new PacketReader(alicePkts.get(0).body());
    check(reader.u32() == 9L && "ENTER_WAITING".equals(PartyModels.readWString(reader)),
        "rejection payload must carry code=9 and ENTER_WAITING");

    check(parties.cancelEnterWaiting(alice).status() == Status.OK, "cancelEnterWaiting ok");
    var afterCancel = parties.changePartyInfo(alice, serial, "LegitRaid", "TownA", 9999, 4, 3, "", false);
    check(afterCancel.status() == Status.OK
        && afterCancel.party().stageHash() == 9999
        && "EndgameRaid".equals(afterCancel.party().stageId())
        && afterCancel.party().difficulty() == 4,
        "changePartyInfo must succeed after cancelEnterWaiting");

    // Waiting TTL expiry also unlocks changePartyInfo.
    check(parties.startEnterWaiting(alice, 0).status() == Status.NOT_READY, "re-enter waiting");
    clockNs.addAndGet(PartyModels.ENTER_WAITING_TTL_NS + 1L);
    var afterTimeout = parties.changePartyInfo(alice, serial, "AfterTtl", "TownA", 1001, 1, 4, "", false);
    check(afterTimeout.status() == Status.OK && "NoviceStage".equals(afterTimeout.party().stageId()),
        "changePartyInfo must succeed after enterWaiting TTL timeout");
  }

  private static void testStartEnterWaitingRejectsIneligibleMembers() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    Map<Integer, EntryPrereqResult> prereqs = new HashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        null,
        Map.of(2001, "EndgameDungeon"),
        null,
        null,
        null,
        (sess, stageId, stageHash, diff, step) -> prereqs.getOrDefault(sess.characterId(), EntryPrereqResult.OK),
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
        System::nanoTime,
        System::currentTimeMillis,
        null,
        null,
        false);

    Session alice = makeSession(sm, 10, "Alice70", "TownA");
    Session bob = makeSession(sm, 11, "BobAlt", "TownA");
    int serial = parties.createParty(alice, "Carry", "TownA", 2001, "EndgameDungeon", 2, 4, "", false)
        .party().partySerial();
    parties.invite(alice, "BobAlt");
    parties.respondInvite(bob, 0);

    prereqs.put(10, EntryPrereqResult.OK);
    for (String reason : List.of("LEVEL_OUT_OF_RANGE:1:(65,70)", "STAGE_LICENSE_DENIED",
        "INSUFFICIENT_FATIGUE:0<1", "MISSING_ENTRY_TICKET:TicketA")) {
      prereqs.put(11, EntryPrereqResult.deny(reason));
      rx.values().forEach(List::clear);
      var res = parties.startEnterWaiting(alice, 0);
      check(res.status() == Status.INVALID_STATE
          && res.code() == 9
          && res.message().contains("BobAlt")
          && res.message().contains(reason),
          "startEnterWaiting must reject BobAlt for " + reason + ", got: " + res);
      check(!parties.getPartyInfo(serial).enterWaiting(), "enterWaiting must stay false on rejection");
      List<Packet> leaderPkts = rx.getOrDefault(10, List.of());
      check(leaderPkts.stream().noneMatch(p -> p.opcode() == PartyModels.OP_S2C_START_ENTER_WAITING),
          "leader must NOT receive OP_S2C_START_ENTER_WAITING (0xBF48) on rejection");
      Packet lastPkt = leaderPkts.isEmpty() ? null : leaderPkts.get(leaderPkts.size() - 1);
      check(lastPkt != null
          && lastPkt.opcode() == PartyModels.OP_S2C_CANCEL_ENTER_WAITING
          && lastPkt.body().length == 0,
          "leader must receive 0-byte OP_S2C_CANCEL_ENTER_WAITING (0x79B2) on rejection");
    }

    // Offline member must also be rejected when validator is configured.
    prereqs.put(11, EntryPrereqResult.OK);
    dropSession(sm, bob);
    var offlineRes = parties.startEnterWaiting(alice, 0);
    check(offlineRes.status() == Status.INVALID_STATE
        && offlineRes.message().contains("BobAlt")
        && offlineRes.message().contains("MEMBER_OFFLINE"),
        "startEnterWaiting must reject offline member instead of silently pruning/skipping: " + offlineRes);
  }

  private static void testTryCompleteEnterWaitingRechecksAndCancelsOnDrift() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicBoolean bobEligible = new AtomicBoolean(true);
    AtomicInteger bobMaxStep = new AtomicInteger(10);
    StageReferences.Maze maze = makeSampleMaze();
    PartyRuntimeService parties = new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        null,
        Map.of(3001, "ParallelMaze_Stage"),
        maze,
        null,
        s -> new MemberMazeEligibility(60_000L, s.characterId() == 21 ? bobMaxStep.get() : 10),
        (sess, stageId, stageHash, diff, step) ->
            (sess.characterId() == 21 && !bobEligible.get())
                ? EntryPrereqResult.deny("INSUFFICIENT_FATIGUE:0<1")
                : EntryPrereqResult.OK,
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
        System::nanoTime,
        System::currentTimeMillis,
        null,
        null,
        false);

    Session alice = makeSession(sm, 20, "Alice", "TownA");
    Session bob = makeSession(sm, 21, "Bob", "TownA");
    int serial = parties.createParty(alice, "Maze", "TownA", 3001, "ParallelMaze_Stage", 1, 4, "", false)
        .party().partySerial();
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);

    // Case A: Entry prereq drifts during enterWaiting (fatigue drops to 0 before Bob clicks ready).
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    var waitA = parties.startEnterWaiting(alice, 2);
    check(waitA.status() == Status.NOT_READY && waitA.party().enterWaiting(), "waiting started");
    bobEligible.set(false);
    rx.values().forEach(List::clear);

    var readyA = parties.setReady(bob, true);
    check(readyA.status() == Status.OK, "setReady processed");
    check(!parties.getPartyInfo(serial).enterWaiting(), "enterWaiting cancelled on prereq drift");
    check(parties.getPartyInfo(serial).members().stream().noneMatch(PartyModels.MemberSnapshot::ready),
        "all member ready flags reset on cancel");
    check(!parties.dungeonSync().hasActiveRun(serial), "no dungeon run launched on prereq drift");
    check(rx.getOrDefault(20, List.of()).stream()
        .anyMatch(p -> p.opcode() == PartyModels.OP_S2C_CANCEL_ENTER_WAITING),
        "Alice received OP_S2C_CANCEL_ENTER_WAITING");
    check(rx.getOrDefault(21, List.of()).stream()
        .anyMatch(p -> p.opcode() == PartyModels.OP_S2C_CANCEL_ENTER_WAITING),
        "Bob received OP_S2C_CANCEL_ENTER_WAITING");
    check(rx.getOrDefault(20, List.of()).stream()
        .noneMatch(p -> p.opcode() == PartyModels.OP_S2C_COMPLETE_ENTER_WAITING),
        "no OP_S2C_COMPLETE_ENTER_WAITING sent");

    // Case B: Maze unlocked step drifts during enterWaiting.
    bobEligible.set(true);
    bobMaxStep.set(10);
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready again");
    check(parties.startEnterWaiting(alice, 2).status() == Status.NOT_READY, "waiting started for Case B");
    bobMaxStep.set(1);
    rx.values().forEach(List::clear);

    parties.setReady(bob, true);
    check(!parties.getPartyInfo(serial).enterWaiting(), "enterWaiting cancelled on maze step drift");
    check(!parties.dungeonSync().hasActiveRun(serial), "no run launched on maze step drift");
    check(rx.getOrDefault(20, List.of()).stream()
        .anyMatch(p -> p.opcode() == PartyModels.OP_S2C_CANCEL_ENTER_WAITING),
        "Alice received OP_S2C_CANCEL_ENTER_WAITING on maze step drift");
  }

  private static void testValidateMazeEntryRejectsOfflineMember() {
    SessionManager sm = new SessionManager();
    StageReferences.Maze maze = makeSampleMaze();
    PartyRuntimeService parties = new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> {},
        null,
        Map.of(3001, "ParallelMaze_Stage"),
        maze,
        null,
        s -> new MemberMazeEligibility(60_000L, 10),
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
        System::nanoTime,
        System::currentTimeMillis);

    Session alice = makeSession(sm, 30, "Alice", "TownA");
    Session bob = makeSession(sm, 31, "BobOffline", "TownA");
    int serial = parties.createParty(alice, "MazeOff", "TownA", 3001, "ParallelMaze_Stage", 1, 4, "", false)
        .party().partySerial();
    parties.invite(alice, "BobOffline");
    parties.respondInvite(bob, 0);
    parties.setReady(alice, true);
    parties.setReady(bob, true);

    dropSession(sm, bob);
    var res = parties.startEnterWaiting(alice, 2);
    check(res.status() == Status.INVALID_STATE
        && "MAZE_MEMBER_OFFLINE:BobOffline".equals(res.message()),
        "validateMazeEntryLocked must reject offline member instead of continue-skipping, got: " + res);
    check(!parties.getPartyInfo(serial).enterWaiting(), "enterWaiting must remain false");
    check(!parties.dungeonSync().hasActiveRun(serial), "no maze run launched with offline member");
  }

  @SuppressWarnings("unchecked")
  private static void testProductionGameContextPrereqsAndMazeEligibility() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l139-party-");
    Path dbPath = dir.resolve("l139.db");
    Path resDir = Files.createDirectories(dir.resolve("res"));
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      String stageId = "Endgame_Stage_L70";
      int stageHash = ItemHash.of(stageId);
      String today = DailyGrants.businessDay().toString();
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT)");
        st.execute("INSERT INTO ClassInfo(row_id,Id,ClassType) VALUES(1,'WARRIOR','1')");
        st.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
            + " StageType TEXT, MinimumLevelToGetLicense TEXT, EnterLevelRange TEXT,"
            + " OpenAllDifficultiesByLevelUp TEXT, MaxDailyPlayCount TEXT)");
        st.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, Id TEXT,"
            + " _parent_table TEXT, _parent_row_id TEXT, _ordinal INTEGER)");
        st.execute("INSERT INTO StageInfo(row_id,Id,StageType,MinimumLevelToGetLicense,EnterLevelRange,"
            + "OpenAllDifficultiesByLevelUp,MaxDailyPlayCount) VALUES(1,'" + stageId
            + "','STAGE','65','(65,70)','false','0')");
        st.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT,"
            + " difficulty TEXT, source TEXT)");
        st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
        st.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(quest_id TEXT, event TEXT,"
            + " stage_id TEXT, difficulty TEXT)");
        st.execute("CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT)");
        st.execute("CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT)");
        st.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER)");
        st.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT,"
            + " PRIMARY KEY(stage_id, difficulty))");
        st.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT,"
            + " difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT,"
            + " PRIMARY KEY(character_id, stage_id, difficulty))");
        st.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
        st.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY,"
            + " business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0,"
            + " membership_spent INTEGER NOT NULL DEFAULT 0)");
        st.execute("INSERT OR IGNORE INTO stage_difficulty_enum(name,wire_value) VALUES('NORMAL',0)");
        st.execute("INSERT OR IGNORE INTO stage_difficulty_enum(name,wire_value) VALUES('HARD',1)");
        st.execute("INSERT OR IGNORE INTO stage_difficulty_rule(stage_id,difficulty) VALUES('" + stageId + "','NORMAL')");
        st.execute("INSERT OR IGNORE INTO stage_difficulty_rule(stage_id,difficulty) VALUES('" + stageId + "','HARD')");
        st.execute("INSERT OR REPLACE INTO fatigue_rule(id,base_max) VALUES(1,70)");

        // Accounts & characters
        for (int id = 101; id <= 105; id++) {
          st.execute("INSERT INTO account(id,login,password_hash,publisher) VALUES(" + id + ",'u" + id + "','h','t')");
        }
        st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,dia,"
            + "created_at,updated_at) VALUES(101,101,0,'Leader70',1,70,0,1000,0,'2026-01-01','2026-01-01')");
        st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,dia,"
            + "created_at,updated_at) VALUES(102,102,0,'AltLv1',1,1,0,0,0,'2026-01-01','2026-01-01')");
        st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,dia,"
            + "created_at,updated_at) VALUES(103,103,0,'NoLicense70',1,70,0,0,0,'2026-01-01','2026-01-01')");
        st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,dia,"
            + "created_at,updated_at) VALUES(104,104,0,'ZeroFatigue70',1,70,0,0,0,'2026-01-01','2026-01-01')");
        st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,dia,"
            + "created_at,updated_at) VALUES(105,105,0,'Valid70',1,70,0,1000,0,'2026-01-01','2026-01-01')");

        // Grant HARD license to 101, 104, 105 (NOT 102, NOT 103).
        st.execute("INSERT INTO character_stage_license(character_id,stage_id,difficulty,oid,license_type,source)"
            + " VALUES(101,'" + stageId + "','HARD',1,0,'test')");
        st.execute("INSERT INTO character_stage_license(character_id,stage_id,difficulty,oid,license_type,source)"
            + " VALUES(104,'" + stageId + "','HARD',2,0,'test')");
        st.execute("INSERT INTO character_stage_license(character_id,stage_id,difficulty,oid,license_type,source)"
            + " VALUES(105,'" + stageId + "','HARD',3,0,'test')");

        // Zero fatigue for 104 on today's business day.
        st.execute("INSERT INTO character_fatigue(character_id,business_day,base_spent,membership_spent)"
            + " VALUES(104,'" + today + "',70,0)");

        // Legacy persisted maze progress in p12_progression_state for 101 (step 4) & 105 (step 7), none for 102.
        st.execute("CREATE TABLE IF NOT EXISTS p12_progression_state("
            + "character_id INTEGER NOT NULL, state_key TEXT NOT NULL, state_value TEXT NOT NULL DEFAULT '',"
            + " level_value INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,"
            + " PRIMARY KEY (character_id, state_key))");
        st.execute("INSERT INTO p12_progression_state(character_id,state_key,state_value,level_value,updated_at)"
            + " VALUES(101,'parallel_maze_unlocked_step','',4,1)");
        st.execute("INSERT INTO p12_progression_state(character_id,state_key,state_value,level_value,updated_at)"
            + " VALUES(105,'parallel_maze_unlocked_step','',7,1)");
      }

      // Verify PartyMazeProgressStore reads legacy p12_progression_state (P19) and persists to party_maze_progress.
      StageReferences.Maze sampleMaze = makeSampleMaze();
      PartyMazeProgressStore progressStore = new PartyMazeProgressStore(db);
      check(progressStore.maxUnlockedStep(105, null) == 7,
          "PartyMazeProgressStore must fall back to p12_progression_state step 7 for char 105");
      check(progressStore.maxUnlockedStep(101, sampleMaze) == 4,
          "PartyMazeProgressStore must fall back to p12_progression_state step 4 for char 101");
      check(progressStore.maxUnlockedStep(102, sampleMaze) == 1,
          "PartyMazeProgressStore must return baseline step 1 when no progress exists");
      // Record clear on char 102 (step 1 -> unlocks step 2) and verify reload from party_maze_progress.
      check(progressStore.recordClear(102, sampleMaze, 1, true, 123456L) == 2,
          "recordClear(102, step=1) must advance unlocked step to 2");
      PartyMazeProgressStore reloadedStore = new PartyMazeProgressStore(db);
      check(reloadedStore.maxUnlockedStep(102, sampleMaze) == 2,
          "Reloaded PartyMazeProgressStore must persist step 2 in party_maze_progress");
      check(reloadedStore.maxUnlockedStep(105, sampleMaze) == 7,
          "Reloaded PartyMazeProgressStore must still preserve legacy step 7");

      String prevRoot = System.getProperty("jfzr.resourceRoot");
      System.setProperty("jfzr.resourceRoot", resDir.toString());
      ServerConfig cfg = ServerConfig.load();
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(cfg, db)) {
        PartyRuntimeService live = new PartyRuntimeService(ctx);
        Session leader = makeSession(ctx.sessions(), 101, "u101", "TownA");
        Session altLv1 = makeSession(ctx.sessions(), 102, "u102", "TownA");
        Session noLic = makeSession(ctx.sessions(), 103, "u103", "TownA");
        Session zeroFat = makeSession(ctx.sessions(), 104, "u104", "TownA");
        Session valid = makeSession(ctx.sessions(), 105, "u105", "TownA");

        // 1) Verify buildDefaultEligibility reads PartyMazeProgressStore + legacy fallback and never returns UNLIMITED_STEP.
        Field eligField = PartyRuntimeService.class.getDeclaredField("memberEligibility");
        eligField.setAccessible(true);
        Function<Session, MemberMazeEligibility> eligFn =
            (Function<Session, MemberMazeEligibility>) eligField.get(live);
        MemberMazeEligibility leaderElig = eligFn.apply(leader);
        MemberMazeEligibility altElig = eligFn.apply(altLv1);
        MemberMazeEligibility noLicElig = eligFn.apply(noLic);
        MemberMazeEligibility validElig = eligFn.apply(valid);
        check(leaderElig.maxUnlockedStep() == 4,
            "Leader70 legacy maze unlocked step must be 4, got " + leaderElig.maxUnlockedStep());
        check(validElig.maxUnlockedStep() == 7,
            "Valid70 legacy maze unlocked step must be 7, got " + validElig.maxUnlockedStep());
        check(altElig.maxUnlockedStep() == 2,
            "AltLv1 persisted party_maze_progress step must be 2, got " + altElig.maxUnlockedStep());
        check(noLicElig.maxUnlockedStep() != MemberMazeEligibility.UNLIMITED_STEP && noLicElig.maxUnlockedStep() <= 1,
            "NoLicense70 without maze progress must NOT get UNLIMITED_STEP, got " + noLicElig.maxUnlockedStep());

        // 2) Leader70 + AltLv1 -> rejected for LEVEL_OUT_OF_RANGE.
        int serial = live.createParty(leader, "LiveTest", "TownA", stageHash, stageId, 1, 4, "", false)
            .party().partySerial();
        check(live.invite(leader, "AltLv1").status() == Status.OK, "invite AltLv1 ok");
        check(live.respondInvite(altLv1, 0).status() == Status.OK, "AltLv1 joined");
        var lv1Res = live.startEnterWaiting(leader, 0);
        check(lv1Res.status() == Status.INVALID_STATE && lv1Res.message().contains("LEVEL_OUT_OF_RANGE"),
            "Lv1 member must be rejected for LEVEL_OUT_OF_RANGE, got: " + lv1Res);
        live.leave(altLv1);

        // 3) Leader70 + NoLicense70 -> rejected for STAGE_LICENSE_DENIED.
        check(live.invite(leader, "NoLicense70").status() == Status.OK, "invite NoLicense70 ok");
        check(live.respondInvite(noLic, 0).status() == Status.OK, "NoLicense70 joined");
        var noLicRes = live.startEnterWaiting(leader, 0);
        check(noLicRes.status() == Status.INVALID_STATE && noLicRes.message().contains("STAGE_LICENSE_DENIED"),
            "Member without license must be rejected for STAGE_LICENSE_DENIED, got: " + noLicRes);
        live.leave(noLic);

        // 4) Leader70 + ZeroFatigue70 -> rejected for INSUFFICIENT_FATIGUE.
        check(live.invite(leader, "ZeroFatigue70").status() == Status.OK, "invite ZeroFatigue70 ok");
        check(live.respondInvite(zeroFat, 0).status() == Status.OK, "ZeroFatigue70 joined");
        var zeroFatRes = live.startEnterWaiting(leader, 0);
        check(zeroFatRes.status() == Status.INVALID_STATE && zeroFatRes.message().contains("INSUFFICIENT_FATIGUE"),
            "Member with 0 fatigue must be rejected for INSUFFICIENT_FATIGUE, got: " + zeroFatRes);
        live.leave(zeroFat);

        // 5) Leader70 + Valid70 -> allowed and launches!
        check(live.invite(leader, "Valid70").status() == Status.OK, "invite Valid70 ok");
        check(live.respondInvite(valid, 0).status() == Status.OK, "Valid70 joined");
        check(live.setReady(leader, true).status() == Status.OK, "Leader70 ready");
        check(live.setReady(valid, true).status() == Status.OK, "Valid70 ready");
        var okRes = live.startEnterWaiting(leader, 0);
        check(okRes.status() == Status.OK && live.dungeonSync().hasActiveRun(serial),
            "Full-prereq party must launch cleanly, got: " + okRes);
        live.completePartyRun(serial);

        // 6) Unconfigured stage clears stageId (P18) and remains backward compatible.
        var unconfInfo = live.changePartyInfo(leader, serial, "Unconf", "TownA", 0, 0, 4, "", false);
        check(unconfInfo.status() == Status.OK
                && unconfInfo.party().stageHash() == 0
                && "".equals(unconfInfo.party().stageId()),
            "change to unconfigured stageHash=0 must succeed and clear stageId, got: " + unconfInfo);
        check("".equals(live.getPartyInfo(serial).stageId()),
            "party snapshot stageId must be empty after stageHash=0");
        check(live.setReady(leader, true).status() == Status.OK, "Leader70 ready unconf");
        check(live.setReady(valid, true).status() == Status.OK, "Valid70 ready unconf");
        var unconfRes = live.startEnterWaiting(leader, 0);
        check(unconfRes.status() == Status.OK, "Unconfigured stage remains backward compatible: " + unconfRes);
      } finally {
        if (prevRoot == null) {
          System.clearProperty("jfzr.resourceRoot");
        } else {
          System.setProperty("jfzr.resourceRoot", prevRoot);
        }
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(resDir);
      Files.deleteIfExists(dir);
    }
  }

  public static void main(String[] args) throws Exception {
    testChangePartyInfoBlockedDuringEnterWaiting();
    testStartEnterWaitingRejectsIneligibleMembers();
    testTryCompleteEnterWaitingRechecksAndCancelsOnDrift();
    testValidateMazeEntryRejectsOfflineMember();
    testProductionGameContextPrereqsAndMazeEligibility();
    System.out.println("PASS: L139EntryPrereqAndWaitingLockTest (all 5 suites)");
  }
}
