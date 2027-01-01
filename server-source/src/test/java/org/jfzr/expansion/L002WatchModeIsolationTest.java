// 【模块职责】确定性回归验证 L002 只读观战闭环、0xE34F/0x6B10 线协议、写隔离闸门、四重校验与全路径防泄漏清理。
// 【上游入口与下游输出】独立 main 入口，使用临时 SQLite 库与 EmbeddedChannel 驱动 org.jfzr.expansion.l002 全类。
// 【线程模型与不变量】每个用例清空注册表与风控计数；断言 WatchLoadEnd 严格为 0x6B10 (27408) 而非 0xADB2。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增观战校验或写操作码后补充对应断言并重新编译执行本测试。

package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l002.DevEnvGuardRouter_PR997;
import org.jfzr.expansion.l002.L002FairPlayBridge_PR997;
import org.jfzr.expansion.l002.L002SpectatorWriteGuard;
import org.jfzr.expansion.l002.L002WatchModeCodec;
import org.jfzr.expansion.l002.L002WatchModeRegistry;
import org.jfzr.expansion.l002.L002WatchSnapshotBuilder;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageG12LifecycleBridge;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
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
      testStageLobbyDisconnectCleanupAndRechallengeLocks(dir);
      testStageLobbyLazyInactiveChannelSweep(dir);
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

  private static void testStageLobbyDisconnectCleanupAndRechallengeLocks(Path dir) throws Exception {
    Path dbPath = dir.resolve("stage_lobby_disconnect.db");
    Path resDir = resolveResourceMinimalDir();
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    EmbeddedChannel hostCh = new EmbeddedChannel();
    EmbeddedChannel watcher1Ch = new EmbeddedChannel();
    EmbeddedChannel watcher2Ch = new EmbeddedChannel();
    int hostCharId = 0;
    int watcher1CharId = 0;
    int watcher2CharId = 0;
    try {
      System.setProperty("jfzr.db.path", dbPath.toString());
      System.setProperty("jfzr.resource.root", resDir.toString());
      ServerConfig config = ServerConfig.load();
      try (Database wdb = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
        wdb.applySchema();
        try (GameContext context = newGameContext(config, wdb)) {
          GameHandler handler = new GameHandler(context);
          Session host = seedGameSession(context, hostCh, "l002_disc_host", "DiscHost", 1, 9301, false, "Ep05Stage01");
          Session w1 = seedGameSession(context, watcher1Ch, "l002_disc_w1", "DiscW1", 2, 9302, true, "Ep01Village01");
          Session w2 = seedGameSession(context, watcher2Ch, "l002_disc_w2", "DiscW2", 3, 9303, true, "Ep01Village01");
          hostCharId = host.characterId();
          watcher1CharId = w1.characterId();
          watcher2CharId = w2.characterId();
          verifyGameHandlerDisconnectWatchCleanup(wdb, context, handler, host, w1, w2, hostCh, watcher1Ch, watcher2Ch);
        } finally {
          P12WaveRouter.shutdownBatchEngine(wdb);
        }
      }
    } finally {
      StageLobbyStateStore.forgetSession(hostCharId);
      StageLobbyStateStore.forgetSession(watcher1CharId);
      StageLobbyStateStore.forgetSession(watcher2CharId);
      hostCh.finishAndReleaseAll();
      watcher1Ch.finishAndReleaseAll();
      watcher2Ch.finishAndReleaseAll();
      restoreSystemProperty("jfzr.db.path", prevDb);
      restoreSystemProperty("jfzr.resource.root", prevRes);
    }
  }

  private static void verifyGameHandlerDisconnectWatchCleanup(
      Database wdb,
      GameContext context,
      GameHandler handler,
      Session host,
      Session w1,
      Session w2,
      EmbeddedChannel hostCh,
      EmbeddedChannel w1Ch,
      EmbeddedChannel w2Ch) throws Exception {
    long hostRoom = StageG12LifecycleBridge.resolveWatchableRoomNumber(host, host.characterId());
    StageG12LifecycleBridge.onSectorRenewed(wdb, host, 1);
    P12WaveStateDao dao = new P12WaveStateDao(wdb, P12WaveRouter.batchEngineFor(wdb));
    byte[] watchBody = new PacketWriter().u32((int) hostRoom).toByteArray();
    Map<String, Object> w1Overrides = new java.util.HashMap<>();
    P12CombatStageService.handleWave1(
        context, dao, w1.characterId(), w1, "StageSystem",
        new Packet(P12CombatStageService.OP_WATCH_STAGE, watchBody), w1Overrides);
    check(Long.valueOf(hostRoom).equals(w1Overrides.get("RoomNumber")),
        "watcher1 joined watchable room");
    Map<String, Object> w2Overrides = new java.util.HashMap<>();
    P12CombatStageService.handleWave1(
        context, dao, w2.characterId(), w2, "StageSystem",
        new Packet(P12CombatStageService.OP_WATCH_STAGE, watchBody), w2Overrides);
    check(Long.valueOf(hostRoom).equals(w2Overrides.get("RoomNumber")),
        "watcher2 joined watchable room");
    drainEmbeddedPackets(w1Ch);
    drainEmbeddedPackets(w2Ch);

    // Populate RECHALLENGE_LOCKS for host and watcher1
    P12CombatStageService.handleWave1(
        context, dao, host.characterId(), host, "StageSystem",
        new Packet(P12CombatStageService.OP_REQUEST_RECHALLENGE, new byte[0]),
        new java.util.HashMap<>());
    P12CombatStageService.handleWave1(
        context, dao, w1.characterId(), w1, "StageSystem",
        new Packet(P12CombatStageService.OP_REQUEST_RECHALLENGE, new byte[0]),
        new java.util.HashMap<>());
    drainEmbeddedPackets(hostCh);
    drainEmbeddedPackets(w1Ch);
    check(StageLobbyStateStore.hasRechallengeLock(host.characterId()),
        "host RECHALLENGE_LOCKS entry populated before disconnect");
    check(StageLobbyStateStore.hasRechallengeLock(w1.characterId()),
        "watcher1 RECHALLENGE_LOCKS entry populated before disconnect");

    // Watcher1 disconnects via GameHandler.onDisconnect
    handler.onDisconnect(w1);
    check(!StageLobbyStateStore.spectatorsForRoom(hostRoom).contains(w1.characterId()),
        "watcher1 removed from ROOM_SPECTATORS on disconnect");
    check(!staticMapContainsKey("SPECTATOR_ROOM", w1.characterId()),
        "watcher1 removed from SPECTATOR_ROOM on disconnect");
    check(!StageLobbyStateStore.hasRechallengeLock(w1.characterId()),
        "watcher1 removed from RECHALLENGE_LOCKS on disconnect");
    check(StageLobbyStateStore.spectatorsForRoom(hostRoom).contains(w2.characterId()),
        "watcher2 remains in ROOM_SPECTATORS after watcher1 disconnect");

    // Host disconnects via GameHandler.onDisconnect
    handler.onDisconnect(host);
    check("CLOSED".equals(readWatchRoomState(wdb, hostRoom)),
        "host disconnect closes g12_watchable_stage_room");
    check(!staticMapContainsKey("ROOM_SPECTATORS", hostRoom),
        "host disconnect removes room from ROOM_SPECTATORS");
    check(!staticMapContainsKey("SPECTATOR_ROOM", w2.characterId()),
        "host disconnect removes remaining spectator from SPECTATOR_ROOM");
    check(!StageLobbyStateStore.isHostSessionTracked(host.characterId()),
        "host disconnect removes host from TRACKED_HOST_SESSIONS");
    check(!StageLobbyStateStore.hasRechallengeLock(host.characterId()),
        "host disconnect removes host from RECHALLENGE_LOCKS");
    List<Packet> closePushes = drainEmbeddedPackets(w2Ch);
    check(closePushes.size() == 1 && closePushes.get(0).opcode() == StageLobbyStateStore.S2C_STAGE_MOVE_FINISHED,
        "host disconnect notifies remaining spectator with StageMoveFinished(19661)");
  }

  private static void testStageLobbyLazyInactiveChannelSweep(Path dir) throws Exception {
    Path dbPath = dir.resolve("stage_lobby_lazy_sweep.db");
    Path resDir = resolveResourceMinimalDir();
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    EmbeddedChannel hostCh = new EmbeddedChannel();
    EmbeddedChannel watcherCh = new EmbeddedChannel();
    int hostCharId = 0;
    int watcherCharId = 0;
    try {
      System.setProperty("jfzr.db.path", dbPath.toString());
      System.setProperty("jfzr.resource.root", resDir.toString());
      ServerConfig config = ServerConfig.load();
      try (Database wdb = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
        wdb.applySchema();
        try (GameContext context = newGameContext(config, wdb)) {
          Session host = seedGameSession(context, hostCh, "l002_lazy_host", "LazyHost", 1, 9401, false, "Ep05Stage01");
          Session watcher = seedGameSession(context, watcherCh, "l002_lazy_w1", "LazyW1", 2, 9402, true, "Ep01Village01");
          hostCharId = host.characterId();
          watcherCharId = watcher.characterId();
          long hostRoom = StageG12LifecycleBridge.resolveWatchableRoomNumber(host, hostCharId);
          StageG12LifecycleBridge.onSectorRenewed(wdb, host, 1);
          P12WaveStateDao dao = new P12WaveStateDao(wdb, P12WaveRouter.batchEngineFor(wdb));
          byte[] watchBody = new PacketWriter().u32((int) hostRoom).toByteArray();
          Map<String, Object> watchOverrides = new java.util.HashMap<>();
          P12CombatStageService.handleWave1(
              context, dao, watcherCharId, watcher, "StageSystem",
              new Packet(P12CombatStageService.OP_WATCH_STAGE, watchBody), watchOverrides);
          check(Long.valueOf(hostRoom).equals(watchOverrides.get("RoomNumber")),
              "lazy-sweep watcher joined watchable room");
          P12CombatStageService.handleWave1(
              context, dao, hostCharId, host, "StageSystem",
              new Packet(P12CombatStageService.OP_REQUEST_RECHALLENGE, new byte[0]),
              new java.util.HashMap<>());
          P12CombatStageService.handleWave1(
              context, dao, watcherCharId, watcher, "StageSystem",
              new Packet(P12CombatStageService.OP_REQUEST_RECHALLENGE, new byte[0]),
              new java.util.HashMap<>());

          // Close channels abruptly WITHOUT calling onDisconnect or forgetSession
          watcherCh.close();
          check(StageLobbyStateStore.spectatorsForRoom(hostRoom).isEmpty(),
              "spectatorsForRoom lazily sweeps closed-channel spectator");
          check(!staticMapContainsKey("SPECTATOR_ROOM", watcherCharId),
              "lazy sweep removes closed-channel spectator from SPECTATOR_ROOM");
          check(!StageLobbyStateStore.hasRechallengeLock(watcherCharId),
              "lazy sweep removes closed-channel spectator from RECHALLENGE_LOCKS");

          hostCh.close();
          check(StageLobbyStateStore.sweepInactiveSessions() >= 1,
              "sweepInactiveSessions evicts closed-channel host");
          check(!StageLobbyStateStore.isHostSessionTracked(hostCharId),
              "lazy sweep removes closed-channel host from TRACKED_HOST_SESSIONS");
          check(!StageLobbyStateStore.hasRechallengeLock(hostCharId),
              "lazy sweep removes closed-channel host from RECHALLENGE_LOCKS");
        } finally {
          P12WaveRouter.shutdownBatchEngine(wdb);
        }
      }
    } finally {
      StageLobbyStateStore.forgetSession(hostCharId);
      StageLobbyStateStore.forgetSession(watcherCharId);
      hostCh.finishAndReleaseAll();
      watcherCh.finishAndReleaseAll();
      restoreSystemProperty("jfzr.db.path", prevDb);
      restoreSystemProperty("jfzr.resource.root", prevRes);
    }
  }

  private static GameContext newGameContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Session seedGameSession(
      GameContext context,
      EmbeddedChannel channel,
      String account,
      String name,
      int classId,
      int serial,
      boolean village,
      String stage) {
    long acctId = context.accounts().findOrCreate(account, "").id();
    var role = context.characters().create(acctId, 0, name, classId);
    Session session = new Session("sess-" + account, channel, Stage.GAME);
    session.account(account);
    session.accountId(acctId);
    context.sessions().claimAccountOwnership(session);
    session.selectCharacter(role);
    session.playerSerial(serial);
    session.villageEntry(village);
    session.currentStage(stage);
    if (!village) {
      session.combatSector("Sector01");
      session.dungeonDifficulty(1);
    }
    return session;
  }

  private static boolean staticMapContainsKey(String fieldName, Object key) throws Exception {
    Field field = StageLobbyStateStore.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    Map<?, ?> map = (Map<?, ?>) field.get(null);
    return map.containsKey(key);
  }

  private static String readWatchRoomState(Database db, long roomNumber) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT state FROM g12_watchable_stage_room WHERE room_number = ?")) {
      ps.setLong(1, roomNumber);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static List<Packet> drainEmbeddedPackets(EmbeddedChannel channel) {
    List<Packet> packets = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      byte[] raw = readRawFrameBytes(msg);
      if (raw == null || raw.length < FrameCodec.HEADER_LEN) {
        continue;
      }
      ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
      int len = bb.getShort(0) & 0xFFFF;
      int op = bb.getShort(4) & 0xFFFF;
      int bodyLen = Math.max(0, Math.min(len, raw.length) - FrameCodec.HEADER_LEN);
      byte[] body = new byte[bodyLen];
      System.arraycopy(raw, FrameCodec.HEADER_LEN, body, 0, bodyLen);
      packets.add(new Packet(op, body));
    }
    return packets;
  }

  private static byte[] readRawFrameBytes(Object msg) {
    if (msg instanceof ByteBuf buf) {
      try {
        byte[] raw = new byte[buf.readableBytes()];
        buf.readBytes(raw);
        return raw;
      } finally {
        buf.release();
      }
    }
    return msg instanceof byte[] bytes ? bytes : null;
  }

  private static Path resolveResourceMinimalDir() {
    if (Files.isDirectory(Path.of("resource-minimal"))) {
      return Path.of("resource-minimal").toAbsolutePath();
    }
    return Path.of("../resource-minimal").toAbsolutePath();
  }

  private static void restoreSystemProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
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
