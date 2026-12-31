// 【模块职责】验证 L100_DisconnectLifecycleGuard 在正常退出、异常强断、部分空参与重复调用场景下的清理与幂等性。
// 【上游入口与下游输出】独立 Java 回归测试入口，覆盖五类服务的断线清理及内部 Map 零残留断言。
// 【线程模型与不变量】单线程隔离构造临时服务实例，结束后清空静态观战表，不污染外部状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L100_DisconnectLifecycleGuard 后须重跑本测试并确保 0 退出码。
package org.jfzr.redteam.guards;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.feature.zenith.EndlessRiftSessionService;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L100_DisconnectLifecycleGuardTest {

  public static void main(String[] args) throws Exception {
    testNormalDisconnectCleansAllFiveServices();
    testAbruptDisconnectAndNullSafety();
    testActivePartyRunPreservedUntilCompletedOrEmpty();
    testRepeatedCallsAreIdempotent();
    System.out.println("L100_DisconnectLifecycleGuardTest: ALL PASSED");
  }

  private static void testNormalDisconnectCleansAllFiveServices() throws Exception {
    int charId = 10001;
    int playerSerial = 20001;
    int partySerial = 30001;
    long nowMs = 1_700_000_000_000L;

    Session session = newSession(charId, playerSerial);
    BuffTickScheduler buffScheduler = new BuffTickScheduler(pkt -> {}, eff -> {});
    PartyDungeonSync dungeonSync = new PartyDungeonSync();
    EndlessRiftSessionService endlessRift = new EndlessRiftSessionService();
    RoomInviteLobbyService roomLobby = new RoomInviteLobbyService();

    // Populate all 5 services.
    StageLobbyStateStore.observeSession(session);
    buffScheduler.setActorHp(playerSerial, 1000.0, 1000.0);
    buffScheduler.applyBuff(playerSerial, playerSerial, sampleBuffSpec(), nowMs);
    dungeonSync.beginRun(sampleParty(partySerial, charId, playerSerial), "S_TEST", "SEC1", 1, 0);
    dungeonSync.completeRun(partySerial);
    endlessRift.startRun(charId, 42L);
    RoomInviteLobbyService.View created =
        roomLobby.act(charId, "/room create S_TEST", s -> true, nowMs);
    assertTrue("CREATED".equals(created.status()), "room should be created");

    // Pre-conditions: all 5 services hold state.
    assertTrue(staticMapSize(StageLobbyStateStore.class, "TRACKED_HOST_SESSIONS") == 1, "tracked host");
    assertTrue(mapSize(buffScheduler, "actorBuffs") == 1, "actorBuffs populated");
    assertTrue(mapSize(buffScheduler, "actorHps") == 1, "actorHps populated");
    assertTrue(mapSize(dungeonSync, "runs") == 1, "completed run retained before guard");
    assertTrue(mapSize(endlessRift, "sessions") == 1, "endlessRift session populated");
    assertTrue(mapSize(roomLobby, "rooms") == 1, "roomLobby rooms populated");
    assertTrue(mapSize(roomLobby, "membership") == 1, "roomLobby membership populated");

    L100_DisconnectLifecycleGuard.CleanupReport report =
        L100_DisconnectLifecycleGuard.cleanupOnDisconnect(
            session, buffScheduler, dungeonSync, partySerial, endlessRift, roomLobby, nowMs + 1000L);

    assertTrue(!report.hasErrors(), "normal disconnect should have no errors");
    assertTrue(report.stageLobbyCleaned(), "stageLobbyCleaned");
    assertTrue(report.buffSchedulerCleaned(), "buffSchedulerCleaned");
    assertTrue(report.dungeonRunEnded(), "dungeonRunEnded");
    assertTrue(report.endlessRiftCleaned(), "endlessRiftCleaned");
    assertTrue(report.roomLobbyCleaned(), "roomLobbyCleaned");

    // Post-conditions: strictly 0 residual entries everywhere.
    assertTrue(staticMapSize(StageLobbyStateStore.class, "TRACKED_HOST_SESSIONS") == 0, "host cleared");
    assertTrue(mapSize(buffScheduler, "actorBuffs") == 0, "actorBuffs cleared");
    assertTrue(mapSize(buffScheduler, "actorHps") == 0, "actorHps cleared");
    assertTrue(mapSize(dungeonSync, "runs") == 0, "dungeon runs cleared");
    assertTrue(mapSize(endlessRift, "sessions") == 0, "endlessRift cleared");
    assertTrue(mapSize(roomLobby, "rooms") == 0, "roomLobby rooms cleared");
    assertTrue(mapSize(roomLobby, "membership") == 0, "roomLobby membership cleared");
    buffScheduler.close();
  }

  private static void testAbruptDisconnectAndNullSafety() throws Exception {
    // 1. All-null arguments must never throw.
    L100_DisconnectLifecycleGuard.CleanupReport allNull =
        L100_DisconnectLifecycleGuard.cleanupOnDisconnect(null, null, null, 0, null, null, 0L);
    assertTrue(!allNull.hasErrors(), "all-null call must not error");
    assertTrue(!allNull.stageLobbyCleaned() && !allNull.buffSchedulerCleaned()
        && !allNull.dungeonRunEnded() && !allNull.endlessRiftCleaned()
        && !allNull.roomLobbyCleaned(), "all-null should perform no cleanups");

    // 2. Unbound session (charId <= 0, playerSerial <= 0) with a completed dungeon run still ends the run.
    Session unbound = new Session("abrupt-1", null, Stage.GAME);
    PartyDungeonSync dungeonSync = new PartyDungeonSync();
    dungeonSync.beginRun(sampleParty(30002, 10002, 20002), "S_ABRUPT", "SEC1", 1, 0);
    dungeonSync.completeRun(30002);

    L100_DisconnectLifecycleGuard.CleanupReport partial =
        L100_DisconnectLifecycleGuard.cleanupOnDisconnect(
            unbound, null, dungeonSync, 30002, null, null, 1_700_000_000_000L);
    assertTrue(!partial.hasErrors(), "partial cleanup must not error");
    assertTrue(partial.dungeonRunEnded(), "completed run should be cleaned even if session unbound");
    assertTrue(mapSize(dungeonSync, "runs") == 0, "runs should be empty after abrupt cleanup");

    // 3. Abrupt disconnect while player is still inside a room with another member hands over leadership.
    RoomInviteLobbyService roomLobby = new RoomInviteLobbyService();
    long nowMs = 1_700_000_000_000L;
    RoomInviteLobbyService.View created =
        roomLobby.act(10003, "/room create S_COOP", s -> true, nowMs);
    RoomInviteLobbyService.View joined =
        roomLobby.act(10004, "/room join " + created.code(), s -> true, nowMs + 10L);
    assertTrue("JOINED".equals(joined.status()), "second member joined");

    Session leaderSession = newSession(10003, 20003);
    L100_DisconnectLifecycleGuard.cleanupOnDisconnect(
        leaderSession, null, null, 0, null, roomLobby, nowMs + 20L);
    assertTrue(mapSize(roomLobby, "rooms") == 1, "room persists while second member remains");
    assertTrue(mapSize(roomLobby, "membership") == 1, "leader removed from membership");

    Session memberSession = newSession(10004, 20004);
    L100_DisconnectLifecycleGuard.cleanupOnDisconnect(
        memberSession, null, null, 0, null, roomLobby, nowMs + 30L);
    assertTrue(mapSize(roomLobby, "rooms") == 0, "room dropped when last member disconnects");
    assertTrue(mapSize(roomLobby, "membership") == 0, "membership empty");
  }

  private static void testActivePartyRunPreservedUntilCompletedOrEmpty() throws Exception {
    int charA = 10010;
    int charB = 10011;
    int partySerial = 30010;
    PartyDungeonSync dungeonSync = new PartyDungeonSync();

    PartyModels.PartySnapshot twoMemberParty = new PartyModels.PartySnapshot(
        partySerial, "ABC123", "Coop", "KR", 1, "S_COOP", 1, 4, false, true,
        PartyModels.LootRule.FREE_FOR_ALL, charA, "HeroA", false, 0,
        List.of(sampleMember(charA, 20010, "HeroA"), sampleMember(charB, 20011, "HeroB")), "");
    dungeonSync.beginRun(twoMemberParty, "S_COOP", "SEC1", 1, 0);

    // Active run with members still present must NOT be forcibly ended.
    Session sessionA = newSession(charA, 20010);
    L100_DisconnectLifecycleGuard.CleanupReport activeReport =
        L100_DisconnectLifecycleGuard.cleanupOnDisconnect(
            sessionA, null, dungeonSync, partySerial, null, null, 1_700_000_000_000L);
    assertTrue(!activeReport.dungeonRunEnded(), "active non-completed run with members must remain");
    assertTrue(mapSize(dungeonSync, "runs") == 1, "active run still present");

    // Once completed, guard must remove it.
    dungeonSync.completeRun(partySerial);
    L100_DisconnectLifecycleGuard.CleanupReport doneReport =
        L100_DisconnectLifecycleGuard.cleanupOnDisconnect(
            sessionA, null, dungeonSync, partySerial, null, null, 1_700_000_001_000L);
    assertTrue(doneReport.dungeonRunEnded(), "completed run must be ended");
    assertTrue(mapSize(dungeonSync, "runs") == 0, "completed run removed");
  }

  private static void testRepeatedCallsAreIdempotent() throws Exception {
    int charId = 10020;
    int playerSerial = 20020;
    int partySerial = 30020;
    long nowMs = 1_700_000_000_000L;

    Session session = newSession(charId, playerSerial);
    BuffTickScheduler buffScheduler = new BuffTickScheduler(pkt -> {}, eff -> {});
    PartyDungeonSync dungeonSync = new PartyDungeonSync();
    EndlessRiftSessionService endlessRift = new EndlessRiftSessionService();
    RoomInviteLobbyService roomLobby = new RoomInviteLobbyService();

    StageLobbyStateStore.observeSession(session);
    buffScheduler.setActorHp(playerSerial, 500.0, 500.0);
    buffScheduler.applyBuff(playerSerial, playerSerial, sampleBuffSpec(), nowMs);
    dungeonSync.beginRun(sampleParty(partySerial, charId, playerSerial), "S_IDEM", "SEC1", 1, 0);
    dungeonSync.completeRun(partySerial);
    endlessRift.startRun(charId, 99L);
    roomLobby.act(charId, "/room create S_IDEM", s -> true, nowMs);

    L100_DisconnectLifecycleGuard.CleanupReport first =
        L100_DisconnectLifecycleGuard.cleanupOnDisconnect(
            session, buffScheduler, dungeonSync, partySerial, endlessRift, roomLobby, nowMs + 10L);
    L100_DisconnectLifecycleGuard.CleanupReport second =
        L100_DisconnectLifecycleGuard.cleanupOnDisconnect(
            session, buffScheduler, dungeonSync, partySerial, endlessRift, roomLobby, nowMs + 20L);
    L100_DisconnectLifecycleGuard.CleanupReport third =
        L100_DisconnectLifecycleGuard.cleanupOnDisconnect(
            session, buffScheduler, dungeonSync, partySerial, endlessRift, roomLobby, nowMs + 30L);

    assertTrue(!first.hasErrors() && !second.hasErrors() && !third.hasErrors(), "no errors on repeat");
    assertTrue(first.dungeonRunEnded(), "first call ended run");
    assertTrue(!second.dungeonRunEnded() && !third.dungeonRunEnded(), "repeat calls skip absent run");
    assertTrue(staticMapSize(StageLobbyStateStore.class, "TRACKED_HOST_SESSIONS") == 0, "host 0");
    assertTrue(mapSize(buffScheduler, "actorBuffs") == 0, "buffs 0");
    assertTrue(mapSize(buffScheduler, "actorHps") == 0, "hps 0");
    assertTrue(mapSize(dungeonSync, "runs") == 0, "runs 0");
    assertTrue(mapSize(endlessRift, "sessions") == 0, "rift 0");
    assertTrue(mapSize(roomLobby, "rooms") == 0, "rooms 0");
    assertTrue(mapSize(roomLobby, "membership") == 0, "membership 0");
    buffScheduler.close();
  }

  private static Session newSession(int charId, int playerSerial) {
    Session session = new Session("sess-" + charId, null, Stage.GAME);
    session.characterId(charId);
    session.playerSerial(playerSerial);
    return session;
  }

  private static BuffTickScheduler.BuffSpec sampleBuffSpec() {
    return new BuffTickScheduler.BuffSpec(
        "BUFF_TEST_DOT", "DOT", 1, 3, 15_000L, 1_000L, 10.0, 0.0, Map.of(), true, false);
  }

  private static PartyModels.MemberSnapshot sampleMember(int charId, int serial, String name) {
    return new PartyModels.MemberSnapshot(
        charId, serial, name, 1, 70, 1000L, 1000L, 500, 500, "V_HOME", true, false, "", 100L, 0, 100);
  }

  private static PartyModels.PartySnapshot sampleParty(int partySerial, int charId, int serial) {
    return new PartyModels.PartySnapshot(
        partySerial, "RM0001", "SoloRun", "KR", 1, "S_TEST", 1, 4, false, true,
        PartyModels.LootRule.FREE_FOR_ALL, charId, "Hero", false, 0,
        List.of(sampleMember(charId, serial, "Hero")), "");
  }

  private static int mapSize(Object target, String fieldName) throws Exception {
    Field field = target.getClass().getDeclaredField(fieldName);
    field.setAccessible(true);
    return ((Map<?, ?>) field.get(target)).size();
  }

  private static int staticMapSize(Class<?> clazz, String fieldName) throws Exception {
    Field field = clazz.getDeclaredField(fieldName);
    field.setAccessible(true);
    return ((Map<?, ?>) field.get(null)).size();
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }
}
