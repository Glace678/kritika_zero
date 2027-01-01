// 【模块职责】确定性回归验证 L002 只读观战闭环、0xE34F/0x6B10 线协议、写隔离闸门、四重校验与全路径防泄漏清理。
// 【上游入口与下游输出】独立 main 入口，使用临时 SQLite 库与 EmbeddedChannel 驱动 org.jfzr.expansion.l002 全类。
// 【线程模型与不变量】每个用例清空注册表与风控计数；断言 WatchLoadEnd 严格为 0x6B10 (27408) 而非 0xADB2。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增观战校验或写操作码后补充对应断言并重新编译执行本测试。

package org.jfzr.expansion;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoop;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l002.DevEnvGuardRouter_PR997;
import org.jfzr.expansion.l002.L002FairPlayBridge_PR997;
import org.jfzr.expansion.l002.L002SpectatorWriteGuard;
import org.jfzr.expansion.l002.L002WatchModeCodec;
import org.jfzr.expansion.l002.L002WatchModeRegistry;
import org.jfzr.expansion.l002.L002WatchSnapshotBuilder;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L002WatchModeIsolationTest {
  private static int checks;

  private L002WatchModeIsolationTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l002-watch-mode-test-");
    Database db = new Database(dir.resolve("l002_test.db").toString(), SoloBalance.VANILLA);
    try {
      seedGmRoles(db);
      testProtocolConstantsAndWireFidelity();
      testAuthorizedGmAndRefereeWatchSuccess(db);
      testUnauthorizedProbeRejectedAndLogged(db);
      testSpectatorWriteGuardBlocksAllWriteCategories(db);
      testPrivacyPasswordChannelAndLivenessGuards(db);
      testDisconnectAndStageCloseCleanupZeroLeaks(db);
      testDispatcherRegistrationOfAllNineDevEnvRoutes();
      testCrossEventLoopWatchSuccess(db);
      testCrossEventLoopMutualWatchNoDeadlock(db);
      testCrossEventLoopRetiredRoomImmediateReject(db);
      testCloseRaceBetweenSnapshotAndTryBindZeroLeaks(db);
      System.out.println("PASS L002WatchModeIsolationTest checks=" + checks);
    } finally {
      L002WatchModeRegistry.shared().clearAll();
      L002FairPlayBridge_PR997.clearAll();
      db.close();
      deleteRecursively(dir);
    }
  }

  private static void testProtocolConstantsAndWireFidelity() {
    check(L002WatchModeCodec.OP_REQUEST_WATCH_MODE == 0x55C3, "RequestWatchMode is 0x55C3");
    check(L002WatchModeCodec.OP_WATCH_MODE_RESULT == 0xE34F, "WatchModeResult is 0xE34F");
    check(L002WatchModeCodec.OP_WATCH_LOAD_END == 0x6B10, "WatchLoadEnd is 0x6B10");
    check(L002WatchModeCodec.OP_WATCH_LOAD_END == 27408, "WatchLoadEnd decimal is 27408");
    check(
        L002WatchModeCodec.OP_WATCH_LOAD_END != L002WatchModeCodec.FORBIDDEN_FORMULA_WATCH_LOAD_END,
        "WatchLoadEnd must never equal wrong formula value 0xADB2");

    Packet resPkt = L002WatchModeCodec.encodeWatchModeResult(7788, true);
    Map<String, Object> decodedRes = P12BinaryWireCodec.decodeS2c(0xE34F, resPkt.body());
    check(((Number) decodedRes.get("TargetSerial")).intValue() == 7788, "0xE34F TargetSerial matches P12 catalog");
    check(Boolean.TRUE.equals(decodedRes.get("Enable")), "0xE34F Enable matches P12 catalog");

    float[] pos = new float[] {123.5f, 4.25f, -89.0f};
    float[] dir = new float[] {0.0f, 0.0f, 1.0f};
    Packet loadPkt = L002WatchModeCodec.encodeWatchLoadEnd(pos, dir);
    check(loadPkt.opcode() == 27408, "WatchLoadEnd packet opcode is 27408 (0x6B10)");
    Map<String, Object> decodedLoad = P12BinaryWireCodec.decodeS2c(27408, loadPkt.body());
    List<?> wirePos = (List<?>) decodedLoad.get("StartPosition");
    List<?> wireDir = (List<?>) decodedLoad.get("StartDirection");
    check(
        ((Number) wirePos.get(0)).floatValue() == 123.5f
            && ((Number) wirePos.get(1)).floatValue() == 4.25f
            && ((Number) wirePos.get(2)).floatValue() == -89.0f,
        "0x6B10 StartPosition matches P12 catalog");
    check(
        ((Number) wireDir.get(0)).floatValue() == 0.0f
            && ((Number) wireDir.get(1)).floatValue() == 0.0f
            && ((Number) wireDir.get(2)).floatValue() == 1.0f,
        "0x6B10 StartDirection matches P12 catalog");

    check(L002WatchModeCodec.decodeRequestWatchMode(new byte[] {1, 2, 3}) == null, "truncated 0x55C3 rejected");
    check(L002WatchModeCodec.decodeRequestWatchMode(new byte[] {1, 0, 0, 0, 2}) == null, "invalid bool byte rejected");
  }

  private static void testAuthorizedGmAndRefereeWatchSuccess(Database db) {
    L002WatchModeRegistry registry = new L002WatchModeRegistry();
    L002FairPlayBridge_PR997.clearAll();
    Session host = createLiveHostSession("host-1", "player_host", 101, 5001);
    host.scenePosition(new float[] {10.5f, 2.0f, 30.25f});
    host.sceneDirection(new float[] {0.5f, 0.0f, 0.866f});
    host.currentStage("Stage_Test_Dungeon");
    host.combatSector("Sector_Boss");
    host.combatPlayerHp(8800.0);
    host.combatPlayerMp(420.0);
    registry.registerHostRoom(host, 1, false, "", true);

    Session gm = createClientSession("gm-1", "gm_super", 201, 6001);
    registry.bindSessionChannel(gm, 1);

    List<Packet> sent = new ArrayList<>();
    BiConsumer<Session, Packet> sender = (s, p) -> sent.add(p);
    Packet enterReq = L002WatchModeCodec.encodeRequestWatchMode(5001, true);
    DevEnvGuardRouter_PR997.WatchHandleResult res =
        DevEnvGuardRouter_PR997.handleRequestWatchMode(registry, db, gm, enterReq, sender);

    check(res.accepted(), "SUPER_ADMIN watch request accepted");
    check(registry.isSpectating(gm), "GM marked as spectating");
    check(sent.size() == 2, "GM receives WatchModeResult + WatchLoadEnd");
    check(sent.get(0).opcode() == 0xE34F, "first packet is 0xE34F WatchModeResult");
    check(sent.get(1).opcode() == 0x6B10, "second packet is 0x6B10 WatchLoadEnd");

    L002WatchModeCodec.WatchModeResult wireRes = L002WatchModeCodec.decodeWatchModeResult(sent.get(0));
    check(wireRes.targetSerial() == 5001 && wireRes.enable(), "0xE34F confirms TargetSerial=5001 Enable=true");
    L002WatchModeCodec.WatchLoadEnd wireLoad = L002WatchModeCodec.decodeWatchLoadEnd(sent.get(1));
    check(wireLoad.startPosition()[0] == 10.5f && wireLoad.startPosition()[2] == 30.25f, "0x6B10 carries host pos");

    L002WatchSnapshotBuilder.WatchSceneSnapshot snap = res.snapshot();
    check(snap != null && snap.playerHp() == 8800.0 && snap.playerMp() == 420.0, "snapshot carries host HP/MP");
    check("Stage_Test_Dungeon".equals(snap.stageId()) && "Sector_Boss".equals(snap.sectorId()), "snapshot stage/sector");

    // Tournament referee whitelist also succeeds
    Session ref = createClientSession("ref-1", "tournament_ref_01", 202, 6002);
    registry.grantReferee("tournament_ref_01");
    registry.bindSessionChannel(ref, 1);
    List<Packet> refSent = new ArrayList<>();
    DevEnvGuardRouter_PR997.WatchHandleResult refRes =
        DevEnvGuardRouter_PR997.handleRequestWatchMode(registry, db, ref, enterReq, (s, p) -> refSent.add(p));
    check(refRes.accepted() && refSent.size() == 2, "whitelisted referee watch request accepted");
    check(registry.spectatorCount() == 2 && registry.roomCount() == 1, "two spectators bound to one room");

    // Clean exit via Enable=false
    sent.clear();
    Packet exitReq = L002WatchModeCodec.encodeRequestWatchMode(5001, false);
    DevEnvGuardRouter_PR997.WatchHandleResult exitRes =
        DevEnvGuardRouter_PR997.handleRequestWatchMode(registry, db, gm, exitReq, sender);
    check(exitRes.accepted() && !registry.isSpectating(gm), "GM exited watch mode cleanly");
    check(sent.size() == 1 && !L002WatchModeCodec.decodeWatchModeResult(sent.get(0)).enable(), "0xE34F Enable=false sent");
  }

  private static void testUnauthorizedProbeRejectedAndLogged(Database db) throws Exception {
    L002WatchModeRegistry registry = new L002WatchModeRegistry();
    L002FairPlayBridge_PR997.clearAll();
    Session host = createLiveHostSession("host-2", "player_host2", 102, 5002);
    registry.registerHostRoom(host, 1, false, "", true);

    Session intruder = createClientSession("intruder-1", "normal_player", 301, 7001);
    registry.bindSessionChannel(intruder, 1);
    long beforeEvidence = countEvidenceRows(db, 301L);

    List<Packet> sent = new ArrayList<>();
    Packet req = L002WatchModeCodec.encodeRequestWatchMode(5002, true);
    DevEnvGuardRouter_PR997.WatchHandleResult res =
        DevEnvGuardRouter_PR997.handleRequestWatchMode(registry, db, intruder, req, (s, p) -> sent.add(p));

    check(!res.accepted(), "non-GM watch request rejected");
    check(res.rejectReason() == L002WatchModeRegistry.RejectReason.UNAUTHORIZED, "reason is UNAUTHORIZED");
    check(!registry.isSpectating(intruder), "intruder not added to registry");
    check(sent.size() == 1 && !L002WatchModeCodec.decodeWatchModeResult(sent.get(0)).enable(), "returns 0xE34F Enable=false");
    check(L002FairPlayBridge_PR997.violationCount(intruder) == 1, "FairPlay violation counted");
    check(countEvidenceRows(db, 301L) > beforeEvidence, "p9_fairplay_evidence row persisted");

    boolean cheatAllowed = DevEnvGuardRouter_PR997.handleGuardedDevEnv(
        registry, db, intruder, new Packet(DevEnvGuardRouter_PR997.OP_CHEAT, new byte[4]));
    check(!cheatAllowed, "non-GM Cheat opcode hard-rejected");
  }

  private static void testSpectatorWriteGuardBlocksAllWriteCategories(Database db) throws Exception {
    L002WatchModeRegistry registry = new L002WatchModeRegistry();
    L002FairPlayBridge_PR997.clearAll();
    Session host = createLiveHostSession("host-3", "player_host3", 103, 5003);
    registry.registerHostRoom(host, 2, false, "", true);

    Session spec = createClientSession("gm-spec", "gm_operator", 203, 6003);
    registry.bindSessionChannel(spec, 2);
    DevEnvGuardRouter_PR997.WatchHandleResult entered = DevEnvGuardRouter_PR997.handleRequestWatchMode(
        registry, db, spec, L002WatchModeCodec.encodeRequestWatchMode(5003, true), (s, p) -> {});
    check(entered.accepted(), "GM_OPERATOR entered watch mode");

    int[] writeOpcodes = {
      L002SpectatorWriteGuard.OP_REQUEST_PROJECTILE_HIT, // attack/hit
      L002SpectatorWriteGuard.OP_COMBAT_REPORT_04B1,     // combat report
      L002SpectatorWriteGuard.OP_USE_SKILL,              // skill cast
      L002SpectatorWriteGuard.OP_INVENTORY_PICKUP,       // loot pickup
      L002SpectatorWriteGuard.OP_INVENTORY_PACKAGE,      // open box
      L002SpectatorWriteGuard.OP_AOI_POSITION_SYNC,      // movement
      L002SpectatorWriteGuard.OP_STAGE_GATE,             // warp gate
      L002SpectatorWriteGuard.OP_COMBAT_REVIVE,          // revive
      L002SpectatorWriteGuard.OP_STAGE_CLEAR             // settlement
    };

    long beforeEvidence = countEvidenceRows(db, 203L);
    for (int op : writeOpcodes) {
      boolean blocked = L002SpectatorWriteGuard.rejectIfSpectating(registry, spec, op, db);
      check(blocked, "spectator write op 0x" + Integer.toHexString(op) + " must be blocked");
      boolean allowedByHook = L002SpectatorWriteGuard.beforeDispatch(
          registry, spec, new Packet(op, new byte[0]), db);
      check(!allowedByHook, "beforeDispatch returns false for spectator write op 0x" + Integer.toHexString(op));
    }
    check(countEvidenceRows(db, 203L) > beforeEvidence, "spectator write violations logged to p9_fairplay_evidence");
    check(spec.isRevoked() || !spec.channel().isActive(), "repeated high-risk spectator writes trigger disconnect");

    // Non-spectator host is NOT blocked by write guard
    check(
        !L002SpectatorWriteGuard.rejectIfSpectating(
            registry, host, L002SpectatorWriteGuard.OP_USE_SKILL, db),
        "non-spectator normal player is not blocked by write guard");
  }

  private static void testPrivacyPasswordChannelAndLivenessGuards(Database db) {
    L002WatchModeRegistry registry = new L002WatchModeRegistry();
    L002FairPlayBridge_PR997.clearAll();
    Session gm = createClientSession("gm-check", "gm_super", 204, 6004);
    registry.bindSessionChannel(gm, 1);

    // 1. Secret room rejected
    Session secretHost = createLiveHostSession("h-secret", "host_secret", 401, 8001);
    registry.registerHostRoom(secretHost, 1, true, "", true);
    DevEnvGuardRouter_PR997.WatchHandleResult rSecret = DevEnvGuardRouter_PR997.handleRequestWatchMode(
        registry, db, gm, L002WatchModeCodec.encodeRequestWatchMode(8001, true), (s, p) -> {});
    check(!rSecret.accepted() && rSecret.rejectReason() == L002WatchModeRegistry.RejectReason.SECRET_ROOM,
        "secret room rejected");

    // 2. Password room: wrong password rejected, valid password accepted
    Session pwdHost = createLiveHostSession("h-pwd", "host_pwd", 402, 8002);
    registry.registerHostRoom(pwdHost, 1, false, "pass123", true);
    Session gmWrongPwd = createClientSession("gm-wrong-pwd", "gm_super", 205, 6005);
    registry.bindSessionChannel(gmWrongPwd, 1);
    DevEnvGuardRouter_PR997.WatchHandleResult rWrongPwd = DevEnvGuardRouter_PR997.handleRequestWatchMode(
        registry, db, gmWrongPwd, L002WatchModeCodec.encodeRequestWatchMode(8002, true, "wrong"), (s, p) -> {});
    check(!rWrongPwd.accepted() && rWrongPwd.rejectReason() == L002WatchModeRegistry.RejectReason.PASSWORD_MISMATCH,
        "wrong password rejected");
    Session gmRightPwd = createClientSession("gm-right-pwd", "gm_super", 206, 6006);
    registry.bindSessionChannel(gmRightPwd, 1);
    DevEnvGuardRouter_PR997.WatchHandleResult rRightPwd = DevEnvGuardRouter_PR997.handleRequestWatchMode(
        registry, db, gmRightPwd, L002WatchModeCodec.encodeRequestWatchMode(8002, true, "pass123"), (s, p) -> {});
    check(rRightPwd.accepted(), "valid password accepted");
    registry.unbindSpectator(gmRightPwd);

    // 3. Cross-channel rejected
    Session gmCross = createClientSession("gm-cross", "gm_super", 207, 6007);
    registry.bindSessionChannel(gmCross, 1);
    Session crossHost = createLiveHostSession("h-ch2", "host_ch2", 403, 8003);
    registry.registerHostRoom(crossHost, 2, false, "", true);
    DevEnvGuardRouter_PR997.WatchHandleResult rCross = DevEnvGuardRouter_PR997.handleRequestWatchMode(
        registry, db, gmCross, L002WatchModeCodec.encodeRequestWatchMode(8003, true), (s, p) -> {});
    check(!rCross.accepted() && rCross.rejectReason() == L002WatchModeRegistry.RejectReason.CHANNEL_MISMATCH,
        "cross-channel room rejected");

    // 4. Destroyed/replaced StageRoom (leaveStageRoom) rejected fail-closed without NPE
    Session gmLiveness = createClientSession("gm-live", "gm_super", 208, 6008);
    registry.bindSessionChannel(gmLiveness, 1);
    Session replacedHost = createLiveHostSession("h-rep", "host_rep", 404, 8004);
    registry.registerHostRoom(replacedHost, 1, false, "", true);
    replacedHost.leaveStageRoom();
    DevEnvGuardRouter_PR997.WatchHandleResult rDestroyed = DevEnvGuardRouter_PR997.handleRequestWatchMode(
        registry, db, gmLiveness, L002WatchModeCodec.encodeRequestWatchMode(8004, true), (s, p) -> {});
    check(!rDestroyed.accepted() && rDestroyed.rejectReason() == L002WatchModeRegistry.RejectReason.HOST_UNAVAILABLE,
        "destroyed/replaced StageRoom rejected without NPE");

    // 5. Offline host (closed channel) & village host rejected fail-closed without NPE
    Session offlineHost = createLiveHostSession("h-off", "host_off", 405, 8005);
    registry.registerHostRoom(offlineHost, 1, false, "", true);
    offlineHost.channel().close();
    DevEnvGuardRouter_PR997.WatchHandleResult rOffline = DevEnvGuardRouter_PR997.handleRequestWatchMode(
        registry, db, gmLiveness, L002WatchModeCodec.encodeRequestWatchMode(8005, true), (s, p) -> {});
    check(!rOffline.accepted() && rOffline.rejectReason() == L002WatchModeRegistry.RejectReason.HOST_UNAVAILABLE,
        "offline host rejected without NPE");

    Session villageHost = createLiveHostSession("h-vil", "host_vil", 406, 8006);
    registry.registerHostRoom(villageHost, 1, false, "", true);
    villageHost.villageEntry(true);
    DevEnvGuardRouter_PR997.WatchHandleResult rVillage = DevEnvGuardRouter_PR997.handleRequestWatchMode(
        registry, db, gmLiveness, L002WatchModeCodec.encodeRequestWatchMode(8006, true), (s, p) -> {});
    check(!rVillage.accepted() && rVillage.rejectReason() == L002WatchModeRegistry.RejectReason.HOST_UNAVAILABLE,
        "village host rejected without NPE");
  }

  private static void testDisconnectAndStageCloseCleanupZeroLeaks(Database db) {
    L002WatchModeRegistry registry = new L002WatchModeRegistry();
    L002FairPlayBridge_PR997.clearAll();
    Session host = createLiveHostSession("host-clean", "player_clean", 501, 9001);
    registry.registerHostRoom(host, 1, false, "", true);

    Session gm1 = createClientSession("gm-c1", "gm_super", 502, 9002);
    Session gm2 = createClientSession("gm-c2", "gm_operator", 503, 9003);
    registry.bindSessionChannel(gm1, 1);
    registry.bindSessionChannel(gm2, 1);

    Packet req = L002WatchModeCodec.encodeRequestWatchMode(9001, true);
    DevEnvGuardRouter_PR997.handleRequestWatchMode(registry, db, gm1, req, (s, p) -> {});
    DevEnvGuardRouter_PR997.handleRequestWatchMode(registry, db, gm2, req, (s, p) -> {});
    check(registry.spectatorCount() == 2 && registry.roomCount() == 1, "2 spectators registered before cleanup");

    // Spectator 1 disconnects -> spectatorCount drops to 1
    DevEnvGuardRouter_PR997.onSessionDisconnect(registry, gm1, (s, p) -> {});
    check(registry.spectatorCount() == 1 && !registry.isSpectating(gm1), "spectator disconnect cleaned gm1");

    // Host clears stage / returns to village -> remaining spectator evicted + notified with Enable=false
    List<Packet> closeNotices = new ArrayList<>();
    DevEnvGuardRouter_PR997.onHostStageClosed(registry, host, (s, p) -> closeNotices.add(p));
    check(registry.spectatorCount() == 0, "spectator map 100% zero after host stage close");
    check(registry.roomCount() == 0, "room spectator index 100% zero after host stage close");
    check(registry.registeredHostRoomCount() == 0, "host room metadata 100% zero after host stage close");
    check(closeNotices.size() == 1, "remaining spectator notified on host close");
    L002WatchModeCodec.WatchModeResult notice = L002WatchModeCodec.decodeWatchModeResult(closeNotices.get(0));
    check(notice.targetSerial() == 9001 && !notice.enable(), "close notice is 0xE34F Enable=false");

    // Host disconnect path also cleans cleanly when re-registered
    registry.registerHostRoom(host, 1, false, "", true);
    registry.bindSessionChannel(gm2, 1);
    DevEnvGuardRouter_PR997.handleRequestWatchMode(registry, db, gm2, req, (s, p) -> {});
    check(registry.spectatorCount() == 1, "gm2 re-entered watch mode");
    DevEnvGuardRouter_PR997.onSessionDisconnect(registry, host, (s, p) -> {});
    check(registry.spectatorCount() == 0 && registry.roomCount() == 0 && registry.registeredHostRoomCount() == 0,
        "host disconnect cleans all watch tables to exact zero");
  }

  private static void testDispatcherRegistrationOfAllNineDevEnvRoutes() {
    var builder = new UnifiedOpcodeDispatcher.Builder<GameHandler>(P12WaveRouter::isRedlineOpcode);
    DevEnvGuardRouter_PR997.register(builder);
    UnifiedOpcodeDispatcher<GameHandler> dispatcher = builder.freeze(
        op -> false,
        new UnifiedOpcodeDispatcher.Target<>(
            "wire", UnifiedOpcodeDispatcher.Preparation.SESSION, (h, s, p) -> {}),
        new UnifiedOpcodeDispatcher.Target<>(
            "unknown", UnifiedOpcodeDispatcher.Preparation.UNREGISTERED, (h, s, p) -> {}));
    for (int op : DevEnvGuardRouter_PR997.ALL_DEV_ENV_OPCODES) {
      var target = dispatcher.resolve(op, false, false);
      check(target != null && target.name().startsWith("devenv."),
          "DevEnv opcode 0x" + Integer.toHexString(op) + " registered in dispatcher");
    }
  }

  private static void testCrossEventLoopWatchSuccess(Database db) throws Exception {
    runWithTwoWorkerEventLoops((address, worker0, worker1) -> {
      L002WatchModeRegistry registry = new L002WatchModeRegistry();
      L002FairPlayBridge_PR997.clearAll();
      Session host = connectLocalSession(worker0, address, "cross-host", "player_cross", 601, 10001, false);
      Session gm = connectLocalSession(worker1, address, "cross-gm", "gm_super", 602, 10002, true);
      try {
        worker0.submit(() -> {
          host.scenePosition(new float[] {42.5f, 1.5f, -18.0f});
          host.sceneDirection(new float[] {0.0f, 0.0f, 1.0f});
          host.currentStage("Stage_Cross_Loop");
          host.combatSector("Sector_A");
          host.combatPlayerHp(9500.0);
          host.combatPlayerMp(600.0);
        }).sync();
        registry.registerHostRoom(host, 1, false, "", true);
        registry.bindSessionChannel(gm, 1);

        List<Packet> sent = new CopyOnWriteArrayList<>();
        CountDownLatch twoPackets = new CountDownLatch(2);
        BiConsumer<Session, Packet> sender = (s, p) -> {
          sent.add(p);
          twoPackets.countDown();
        };
        Packet req = L002WatchModeCodec.encodeRequestWatchMode(10001, true);
        worker1.submit(() -> DevEnvGuardRouter_PR997.handleRequestWatchMode(registry, db, gm, req, sender)).sync();

        check(twoPackets.await(500, TimeUnit.MILLISECONDS), "cross-EventLoop watch delivers 0xE34F + 0x6B10 within 500ms");
        check(sent.size() == 2 && sent.get(0).opcode() == 0xE34F && sent.get(1).opcode() == 0x6B10,
            "cross-EventLoop packet order is 0xE34F then 0x6B10");
        L002WatchModeCodec.WatchModeResult wireRes = L002WatchModeCodec.decodeWatchModeResult(sent.get(0));
        check(wireRes.targetSerial() == 10001 && wireRes.enable(), "cross-EventLoop 0xE34F enable=true");
        L002WatchModeCodec.WatchLoadEnd wireLoad = L002WatchModeCodec.decodeWatchLoadEnd(sent.get(1));
        check(wireLoad.startPosition()[0] == 42.5f && wireLoad.startPosition()[2] == -18.0f,
            "cross-EventLoop 0x6B10 carries host position");
        check(registry.isSpectating(gm) && registry.spectatorCount() == 1 && registry.roomCount() == 1,
            "cross-EventLoop spectator bound cleanly");
      } finally {
        closeSessionChannel(gm);
        closeSessionChannel(host);
      }
    });
  }

  private static void testCrossEventLoopMutualWatchNoDeadlock(Database db) throws Exception {
    runWithTwoWorkerEventLoops((address, worker0, worker1) -> {
      L002WatchModeRegistry registry = new L002WatchModeRegistry();
      L002FairPlayBridge_PR997.clearAll();
      Session gmA = connectLocalSession(worker0, address, "gm-mutual-a", "gm_super", 611, 10101, false);
      Session gmB = connectLocalSession(worker1, address, "gm-mutual-b", "gm_operator", 612, 10102, false);
      try {
        registry.registerHostRoom(gmA, 1, false, "", true);
        registry.registerHostRoom(gmB, 1, false, "", true);

        List<Packet> sentA = new CopyOnWriteArrayList<>();
        List<Packet> sentB = new CopyOnWriteArrayList<>();
        CountDownLatch allReceipts = new CountDownLatch(4);
        CyclicBarrier simultaneousStart = new CyclicBarrier(2);
        BiConsumer<Session, Packet> senderA = (s, p) -> {
          sentA.add(p);
          allReceipts.countDown();
        };
        BiConsumer<Session, Packet> senderB = (s, p) -> {
          sentB.add(p);
          allReceipts.countDown();
        };

        Packet watchB = L002WatchModeCodec.encodeRequestWatchMode(10102, true);
        Packet watchA = L002WatchModeCodec.encodeRequestWatchMode(10101, true);
        long startNanos = System.nanoTime();
        worker0.execute(() -> {
          awaitBarrier(simultaneousStart);
          DevEnvGuardRouter_PR997.handleRequestWatchMode(registry, db, gmA, watchB, senderA);
        });
        worker1.execute(() -> {
          awaitBarrier(simultaneousStart);
          DevEnvGuardRouter_PR997.handleRequestWatchMode(registry, db, gmB, watchA, senderB);
        });

        boolean completed = allReceipts.await(500, TimeUnit.MILLISECONDS);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        check(completed && elapsedMs < 500, "mutual cross-EventLoop watch completes without deadlock in <500ms");
        check(sentA.size() == 2 && sentA.get(0).opcode() == 0xE34F && sentA.get(1).opcode() == 0x6B10,
            "GM-A received 0xE34F + 0x6B10");
        check(sentB.size() == 2 && sentB.get(0).opcode() == 0xE34F && sentB.get(1).opcode() == 0x6B10,
            "GM-B received 0xE34F + 0x6B10");
        check(registry.spectatorCount() == 2 && registry.roomCount() == 2,
            "both GMs bound as spectators across two rooms");
      } finally {
        closeSessionChannel(gmA);
        closeSessionChannel(gmB);
      }
    });
  }

  private static void testCrossEventLoopRetiredRoomImmediateReject(Database db) throws Exception {
    runWithTwoWorkerEventLoops((address, worker0, worker1) -> {
      L002WatchModeRegistry registry = new L002WatchModeRegistry();
      L002FairPlayBridge_PR997.clearAll();
      Session host = connectLocalSession(worker0, address, "retired-host", "player_ret", 621, 10201, false);
      Session gm = connectLocalSession(worker1, address, "retired-gm", "gm_super", 622, 10202, true);
      try {
        registry.registerHostRoom(host, 1, false, "", true);
        registry.bindSessionChannel(gm, 1);
        worker0.submit(() -> host.stageRoom().retireDeparting()).sync();

        List<Packet> sent = new CopyOnWriteArrayList<>();
        CountDownLatch rejectLatch = new CountDownLatch(1);
        BiConsumer<Session, Packet> sender = (s, p) -> {
          sent.add(p);
          rejectLatch.countDown();
        };
        Packet req = L002WatchModeCodec.encodeRequestWatchMode(10201, true);
        long startNanos = System.nanoTime();
        worker1.execute(() -> DevEnvGuardRouter_PR997.handleRequestWatchMode(registry, db, gm, req, sender));

        boolean received = rejectLatch.await(200, TimeUnit.MILLISECONDS);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        check(received && elapsedMs < 50, "retired StageRoom rejects cross-EventLoop watch in <50ms");
        check(sent.size() == 1 && sent.get(0).opcode() == 0xE34F, "retired room returns single 0xE34F");
        check(!L002WatchModeCodec.decodeWatchModeResult(sent.get(0)).enable(), "retired room returns enable=false");
        check(!registry.isSpectating(gm) && registry.spectatorCount() == 0 && registry.roomCount() == 0,
            "retired room leaves zero spectator bindings");
      } finally {
        closeSessionChannel(gm);
        closeSessionChannel(host);
      }
    });
  }

  private static void testCloseRaceBetweenSnapshotAndTryBindZeroLeaks(Database db) throws Exception {
    runWithTwoWorkerEventLoops((address, worker0, worker1) -> {
      L002WatchModeRegistry registry = new L002WatchModeRegistry();
      L002FairPlayBridge_PR997.clearAll();
      Session host = connectLocalSession(worker0, address, "race-host", "player_race", 631, 10301, false);
      Session gm = connectLocalSession(worker1, address, "race-gm", "gm_super", 632, 10302, true);
      try {
        // Part 1: Direct race between captureAsync callback and tryBindSpectator
        registry.registerHostRoom(host, 1, false, "", true);
        registry.bindSessionChannel(gm, 1);
        L002WatchModeRegistry.AccessDecision decision = registry.validateWatchAccess(db, gm, 10301, "");
        check(decision.allowed() && decision.policy() != null, "race test initial access allowed");

        CountDownLatch callbackDone = new CountDownLatch(1);
        AtomicReference<L002WatchModeRegistry.WatchBinding> bindResult = new AtomicReference<>();
        AtomicReference<L002WatchSnapshotBuilder.WatchSceneSnapshot> snapResult = new AtomicReference<>();
        worker1.execute(() -> L002WatchSnapshotBuilder.captureAsync(
            host,
            decision.policy().expectedRoom(),
            snapshot -> {
              snapResult.set(snapshot);
              registry.onHostRoomClosed(host, (s, p) -> {});
              bindResult.set(registry.tryBindSpectator(gm, decision.policy()));
              callbackDone.countDown();
            }));

        check(callbackDone.await(500, TimeUnit.MILLISECONDS), "captureAsync callback completed");
        check(snapResult.get() != null, "snapshot was captured before room closed");
        check(bindResult.get() == null, "tryBindSpectator returns null after onHostRoomClosed");
        check(registry.spectatorCount() == 0 && registry.roomCount() == 0 && registry.registeredHostRoomCount() == 0,
            "zero spectator/room leak after snapshot-to-bind close race");

        // Part 2: End-to-end router close race while captureAsync is queued on host EventLoop
        registry.registerHostRoom(host, 1, false, "", true);
        List<Packet> sent = new CopyOnWriteArrayList<>();
        CountDownLatch rejectLatch = new CountDownLatch(1);
        CountDownLatch ownerHeld = new CountDownLatch(1);
        CountDownLatch releaseOwner = new CountDownLatch(1);
        worker0.execute(() -> {
          ownerHeld.countDown();
          awaitLatch(releaseOwner);
          DevEnvGuardRouter_PR997.onHostStageClosed(registry, host, (s, p) -> {});
        });
        check(ownerHeld.await(500, TimeUnit.MILLISECONDS), "worker0 acquired gate");

        Packet req = L002WatchModeCodec.encodeRequestWatchMode(10301, true);
        BiConsumer<Session, Packet> sender = (s, p) -> {
          sent.add(p);
          rejectLatch.countDown();
        };
        worker1.submit(() -> DevEnvGuardRouter_PR997.handleRequestWatchMode(registry, db, gm, req, sender)).sync();
        releaseOwner.countDown();

        check(rejectLatch.await(500, TimeUnit.MILLISECONDS), "router close race delivers 0xE34F reject");
        check(sent.size() == 1 && sent.get(0).opcode() == 0xE34F, "router close race sends single 0xE34F");
        check(!L002WatchModeCodec.decodeWatchModeResult(sent.get(0)).enable(), "router close race sends enable=false");
        check(registry.spectatorCount() == 0 && registry.roomCount() == 0 && registry.registeredHostRoomCount() == 0,
            "router close race leaves exact zero registry entries");
      } finally {
        closeSessionChannel(gm);
        closeSessionChannel(host);
      }
    });
  }

  @FunctionalInterface
  private interface TwoWorkerScenario {
    void run(LocalAddress address, EventLoop worker0, EventLoop worker1) throws Exception;
  }

  private static void runWithTwoWorkerEventLoops(TwoWorkerScenario scenario) throws Exception {
    var serverGroup = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var workerGroup = new MultiThreadIoEventLoopGroup(2, LocalIoHandler.newFactory());
    var address = new LocalAddress("l002-watch-loop-" + System.nanoTime());
    Channel serverChannel = null;
    try {
      serverChannel = new ServerBootstrap()
          .group(serverGroup, serverGroup)
          .channel(LocalServerChannel.class)
          .childHandler(new ChannelInitializer<LocalChannel>() {
            @Override
            protected void initChannel(LocalChannel ch) {
              ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
            }
          })
          .bind(address)
          .sync()
          .channel();
      EventLoop worker0 = workerGroup.next();
      EventLoop worker1 = workerGroup.next();
      check(worker0 != worker1, "two-thread MultiThreadIoEventLoopGroup exposes distinct EventLoops");
      scenario.run(address, worker0, worker1);
    } finally {
      if (serverChannel != null) {
        serverChannel.close().syncUninterruptibly();
      }
      workerGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
      serverGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
    }
  }

  private static Session connectLocalSession(
      EventLoop loop,
      LocalAddress address,
      String id,
      String account,
      int charId,
      int serial,
      boolean village) throws Exception {
    Channel ch = new Bootstrap()
        .group(loop)
        .channel(LocalChannel.class)
        .handler(new ChannelInboundHandlerAdapter())
        .connect(address)
        .sync()
        .channel();
    Session session = new Session(id, ch, Stage.GAME);
    session.account(account);
    session.accountId(charId);
    session.characterId(charId);
    session.playerSerial(serial);
    session.villageEntry(village);
    return session;
  }

  private static void closeSessionChannel(Session session) {
    if (session != null && session.channel() != null) {
      session.channel().close().syncUninterruptibly();
    }
  }

  private static void awaitBarrier(CyclicBarrier barrier) {
    try {
      barrier.await(2, TimeUnit.SECONDS);
    } catch (Exception ex) {
      throw new RuntimeException(ex);
    }
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await(2, TimeUnit.SECONDS);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
    }
  }

  private static Session createLiveHostSession(String id, String account, int charId, int serial) {
    Session s = createClientSession(id, account, charId, serial);
    s.villageEntry(false);
    return s;
  }

  private static Session createClientSession(String id, String account, int charId, int serial) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session s = new Session(id, ch, Stage.GAME);
    s.account(account);
    s.accountId(charId);
    s.characterId(charId);
    s.playerSerial(serial);
    return s;
  }

  private static void seedGmRoles(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p9_gm_roles ("
              + "account TEXT PRIMARY KEY, "
              + "role TEXT NOT NULL)");
      st.execute("INSERT OR REPLACE INTO p9_gm_roles(account, role) VALUES('gm_super', 'SUPER_ADMIN')");
      st.execute("INSERT OR REPLACE INTO p9_gm_roles(account, role) VALUES('gm_operator', 'GM_OPERATOR')");
    }
  }

  private static long countEvidenceRows(Database db, long owner) throws Exception {
    try (Connection conn = db.open()) {
      try (PreparedStatement checkTbl = conn.prepareStatement(
          "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_fairplay_evidence'");
          ResultSet rs = checkTbl.executeQuery()) {
        if (!rs.next() || rs.getInt(1) == 0) {
          return 0L;
        }
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT COUNT(*) FROM p9_fairplay_evidence WHERE owner=?")) {
        ps.setLong(1, owner);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : 0L;
        }
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("CHECK FAILED: " + message);
    }
    checks++;
  }

  private static void deleteRecursively(Path root) {
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort temp cleanup
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup
    }
  }
}
