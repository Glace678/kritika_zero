// 【模块职责】表驱动验证四支线路由器纵深会话守卫、P12 二十项直连重叠封杀及 Phase8 广播隔离。
// 【上游入口与下游输出】独立临时库与 EmbeddedChannel 驱动 P4/Phase8/Phase9/P12 路由器入口，校验拒绝与隔离。
// 【线程模型与不变量】单 JVM 无网络，所有测试会话隔离在临时 GameContext 中；不触碰真实存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更支线路由器守卫或广播边界时同步运行本回归与 ZenithDispatchRegression。

package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.config.ServerConfig;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.LoadingGate;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class RouterDefenseInDepthRegression {
  private static final int[] DIRECT_OWNED_OVERLAP = {
    0x082F, 0x22E3, 0x327F, 0x4063, 0x4247, 0x4350, 0x6ED8, 0x6FCB,
    0x77D2, 0x8192, 0x8674, 0x8712, 0xA12B, 0xC01A, 0xC3A1, 0xEA01,
    0xF0B6, 0x67B6, 0xA84E, 0xFE79
  };

  private static final int OP_DEADLY_SKILL_MODE = 0x4DF6;
  private static int assertions;

  private RouterDefenseInDepthRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("RouterDefenseInDepthRegression failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("router-defense-");
    Path dbPath = dir.resolve("fixture.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      try (var conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute(
            "CREATE TABLE IF NOT EXISTS account_protocol_option (account_id INTEGER PRIMARY KEY,"
                + " json_value TEXT NOT NULL DEFAULT '{}', input_command_reset INTEGER NOT NULL DEFAULT 0,"
                + " source TEXT NOT NULL DEFAULT 'fixture', updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        stmt.execute(
            "CREATE TABLE IF NOT EXISTS input_command_default (ordinal INTEGER PRIMARY KEY,"
                + " binding_id TEXT NOT NULL, key_name TEXT NOT NULL, command_name TEXT NOT NULL,"
                + " key_state TEXT NOT NULL, active_state TEXT NOT NULL, with_key TEXT NOT NULL,"
                + " enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL)");
        stmt.execute(
            "INSERT OR IGNORE INTO input_command_default VALUES"
                + " (1,'B1','W','MoveUp','DOWN','NORMAL','',1,'fixture')");
        stmt.execute(
            "CREATE TABLE IF NOT EXISTS account_secondary_password_state"
                + " (account_id INTEGER PRIMARY KEY, is_configured INTEGER NOT NULL DEFAULT 0)");
      }
      try (GameContext ctx = openGameContext(dir, db)) {
        verifyP12DirectOwnedOverlapBlocked(ctx, db);
        verifyFourRouterSessionGuards(ctx, db);
        verifyPhase8BroadcastIsolation(ctx);
        verifyP12FindActiveOpponentSessionGuards(ctx);
        verifyP12DispatchAndSyncPostCommitGuards(ctx);
        verifyPhase8AwakeningExpiryBroadcastGuards(ctx);
        verifyPhase9OfflineSettlementGuards(ctx, db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS RouterDefenseInDepthRegression assertions=" + assertions);
  }

  private static void verifyP12DirectOwnedOverlapBlocked(GameContext ctx, Database db) {
    var ch = new EmbeddedChannel();
    try {
      Session active = makeOwnedSession(ctx, "p12-overlap", ch, "OverlapOwner", 101);
      for (int op : DIRECT_OWNED_OVERLAP) {
        Packet pkt = new Packet(op, new byte[0]);
        drainPackets(ch);
        check(!P12WaveRouter.tryHandle(ctx, active, pkt), "P12 tryHandle must reject overlap 0x" + Integer.toHexString(op));
        check(drainPackets(ch).isEmpty(), "P12 tryHandle overlap emitted packet 0x" + Integer.toHexString(op));
        List<Packet> sink = new ArrayList<>();
        check(!P12WaveRouter.dispatch(db, active, pkt, sink::add), "P12 dispatch must reject overlap 0x" + Integer.toHexString(op));
        check(sink.isEmpty(), "P12 dispatch overlap emitted packet 0x" + Integer.toHexString(op));
      }
      // Unselected characterId <= 0 must be rejected in P12WaveRouter.dispatch
      for (int badCharId : new int[] {-1, 0}) {
        Session unselected = new Session("p12-unselected-" + badCharId, null, Stage.GAME);
        unselected.account("UnselectedUser");
        unselected.characterId(badCharId);
        List<Packet> sink = new ArrayList<>();
        check(
            !P12WaveRouter.dispatch(db, unselected, new Packet(0xA177, new byte[0]), sink::add)
                && sink.isEmpty(),
            "P12 dispatch must reject raid query with characterId=" + badCharId);
        check(
            !P12WaveRouter.dispatch(db, unselected, new Packet(P12ProgressionMiscService.OP_ROLL_DICE, new byte[0]), sink::add)
                && sink.isEmpty(),
            "P12 dispatch must reject wave opcode with characterId=" + badCharId);
      }
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyFourRouterSessionGuards(GameContext ctx, Database db) {
    record RouterProbe(String name, RouterCall call, Packet packet) {}
    List<RouterProbe> probes =
        List.of(
            new RouterProbe("P4FeatureRouter(0xF969)", P4FeatureRouter::handle, new Packet(0xF969, new byte[0])),
            new RouterProbe("P4FeatureRouter(0x78A0)", P4FeatureRouter::handle, new Packet(0x78A0, new byte[0])),
            new RouterProbe("Phase8GameplayRouter(0x1089)", Phase8GameplayRouter::handle, new Packet(0x1089, new byte[0])),
            new RouterProbe("Phase9GameplayRouter(0x12A6)", Phase9GameplayRouter::handle, new Packet(0x12A6, new byte[0])),
            new RouterProbe("P12WaveRouter(0xA177)", P12WaveRouter::tryHandle, new Packet(0xA177, new byte[0])));

    var ch = new EmbeddedChannel();
    try {
      for (RouterProbe probe : probes) {
        // 1. Null session
        check(!probe.call().invoke(ctx, null, probe.packet()), probe.name() + " rejects null session");

        // 2. Non-owner session (not claimed in SessionManager)
        Session nonOwner = new Session("non-owner-" + probe.name(), ch, Stage.GAME);
        nonOwner.account("GhostAccount");
        nonOwner.characterId(101);
        check(!probe.call().invoke(ctx, nonOwner, probe.packet()), probe.name() + " rejects non-owner session");

        // 3. Evicted/stale owner session
        Session stale = makeOwnedSession(ctx, "stale-" + probe.name(), ch, "EvictAcct", 101);
        makeOwnedSession(ctx, "winner-" + probe.name(), ch, "EvictAcct", 101);
        check(!probe.call().invoke(ctx, stale, probe.packet()), probe.name() + " rejects evicted owner session");

        // 4. Revoked session
        Session revoked = makeOwnedSession(ctx, "revoked-" + probe.name(), ch, "RevokeAcct", 101);
        revoked.revoke();
        check(!probe.call().invoke(ctx, revoked, probe.packet()), probe.name() + " rejects revoked session");

        // 5. Loading gate open
        Session loading = makeOwnedSession(ctx, "loading-" + probe.name(), ch, "LoadingAcct", 101);
        loading.gate().open("stage-transition");
        check(!probe.call().invoke(ctx, loading, probe.packet()), probe.name() + " rejects loading-gate-open session");

        // 6. Unselected characterId <= 0
        Session unselected = makeOwnedSession(ctx, "unselected-" + probe.name(), ch, "PreCharAcct", -1);
        check(!probe.call().invoke(ctx, unselected, probe.packet()), probe.name() + " rejects unselected character");
      }

      // P4FeatureRouter read-only pre-character query 0x80EA MUST be allowed for active non-loading owner
      var acct = new org.jfzr.data.dao.AccountDao(db).findOrCreate("PreCharOptionAcct", "");
      Session preCharOwner = makeOwnedSession(ctx, "p4-prechar-ok", ch, "PreCharOptionAcct", -1);
      preCharOwner.accountId(acct.id());
      Packet getOptionPkt = signedPacket(0x80EA, new byte[0]);
      drainPackets(ch);
      check(P4FeatureRouter.handle(ctx, preCharOwner, getOptionPkt),
          "P4FeatureRouter allows pre-character 0x80EA for active owner");
      check(!drainPackets(ch).isEmpty(), "P4FeatureRouter 0x80EA emitted reply");

      // But 0x80EA MUST still be rejected when loading gate is open or revoked
      preCharOwner.gate().open("loading");
      check(!P4FeatureRouter.handle(ctx, preCharOwner, getOptionPkt),
          "P4FeatureRouter rejects 0x80EA when loading gate is open");
      preCharOwner.gate().discard("done");
      preCharOwner.revoke();
      check(!P4FeatureRouter.handle(ctx, preCharOwner, getOptionPkt),
          "P4FeatureRouter rejects 0x80EA when revoked");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static Packet signedPacket(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = 1;
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    int[] header = {total & 0xFF, (total >>> 8) & 0xFF, stream & 0xFF, (stream >>> 8) & 0xFF, opcode & 0xFF, (opcode >>> 8) & 0xFF};
    for (int b : header) {
      crc = crcStep(crc, b);
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i] & 0xFF);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int crcStep(int crc, int input) {
    int value = ((crc >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((crc << 8) & 0xFFFF) ^ value;
  }

  private static void verifyPhase8BroadcastIsolation(GameContext ctx) throws Exception {
    Method broadcast =
        Phase8GameplayRouter.class.getDeclaredMethod(
            "broadcastToSameStage", GameContext.class, Session.class, Packet.class);
    broadcast.setAccessible(true);

    var chSender = new EmbeddedChannel();
    var chSameVillage = new EmbeddedChannel();
    var chOtherVillage = new EmbeddedChannel();
    var chDungeonSameName = new EmbeddedChannel();
    var chRevokedVillage = new EmbeddedChannel();
    var chSameRoom = new EmbeddedChannel();
    var chOtherRoom = new EmbeddedChannel();
    try {
      Session sender = registerGameSession(ctx, "b-sender", chSender, "B_Sender");
      Session sameVillage = registerGameSession(ctx, "b-same-v", chSameVillage, "B_SameV");
      Session otherVillage = registerGameSession(ctx, "b-other-v", chOtherVillage, "B_OtherV");
      Session dungeonSameName = registerGameSession(ctx, "b-dng-same", chDungeonSameName, "B_DngSame");
      Session revokedVillage = registerGameSession(ctx, "b-revoked", chRevokedVillage, "B_Revoked");
      Session sameRoom = registerGameSession(ctx, "b-same-r", chSameRoom, "B_SameR");
      Session otherRoom = registerGameSession(ctx, "b-other-r", chOtherRoom, "B_OtherR");

      // Case 1: Village sender broadcasts only to same-stage active non-revoked village peers
      sender.villageEntry(true);
      sender.currentStage("Village_Alpha");
      sameVillage.villageEntry(true);
      sameVillage.currentStage("Village_Alpha");
      otherVillage.villageEntry(true);
      otherVillage.currentStage("Village_Beta");
      dungeonSameName.villageEntry(false);
      dungeonSameName.currentStage("Village_Alpha");
      revokedVillage.villageEntry(true);
      revokedVillage.currentStage("Village_Alpha");
      revokedVillage.revoke();

      Packet villagePing = Phase8GameplayRouter.rideVehicleReply(0, 1001, 0x1111);
      broadcast.invoke(null, ctx, sender, villagePing);
      check(drainPackets(chSender).size() == 1, "village sender receives own reply");
      check(drainPackets(chSameVillage).size() == 1, "same-village peer receives broadcast");
      check(drainPackets(chOtherVillage).isEmpty(), "different-village peer isolated");
      check(drainPackets(chDungeonSameName).isEmpty(), "dungeon peer isolated from village broadcast");
      check(drainPackets(chRevokedVillage).isEmpty(), "revoked village peer isolated");

      // Case 2: Dungeon sender broadcasts only to self and peers sharing the same StageRoom
      sender.villageEntry(false);
      sender.currentStage("Dungeon_One");
      sameRoom.villageEntry(false);
      sameRoom.currentStage("Dungeon_One");
      shareStageRoom(sender, sameRoom);
      otherRoom.villageEntry(false);
      otherRoom.currentStage("Dungeon_One");
      sameVillage.villageEntry(true);
      sameVillage.currentStage("Dungeon_One");

      Packet dungeonPing = Phase8GameplayRouter.rideVehicleReply(0, 1001, 0x2222);
      broadcast.invoke(null, ctx, sender, dungeonPing);
      check(drainPackets(chSender).size() == 1, "dungeon sender receives own reply");
      check(drainPackets(chSameRoom).size() == 1, "same-stageRoom peer receives dungeon broadcast");
      check(drainPackets(chOtherRoom).isEmpty(), "different-stageRoom peer isolated in same dungeon stage");
      check(drainPackets(chSameVillage).isEmpty(), "village peer isolated from dungeon broadcast");
    } finally {
      chSender.finishAndReleaseAll();
      chSameVillage.finishAndReleaseAll();
      chOtherVillage.finishAndReleaseAll();
      chDungeonSameName.finishAndReleaseAll();
      chRevokedVillage.finishAndReleaseAll();
      chSameRoom.finishAndReleaseAll();
      chOtherRoom.finishAndReleaseAll();
    }
  }

  private static void verifyP12FindActiveOpponentSessionGuards(GameContext ctx) throws Exception {
    Method finder =
        P12WaveRouter.class.getDeclaredMethod(
            "findActiveOpponentSession", GameContext.class, Session.class, int.class);
    finder.setAccessible(true);

    var chReq = new EmbeddedChannel();
    var chOppNonOwner = new EmbeddedChannel();
    var chOppLoading = new EmbeddedChannel();
    var chOppOverflow = new EmbeddedChannel();
    var chOppHealthy = new EmbeddedChannel();
    try {
      Session requester = registerGameSession(ctx, "p12-opp-req", chReq, "P12OppReq");
      requester.characterId(300);

      // 1. 非活跃归属对手会话必须被拒绝
      Session nonOwner = new Session("p12-opp-nonowner", chOppNonOwner, Stage.GAME);
      nonOwner.account("P12OppGhost");
      nonOwner.characterId(301);
      ctx.sessions().add(nonOwner);
      check(
          finder.invoke(null, ctx, requester, 301) == null,
          "findActiveOpponentSession rejects non-owner opponent");

      // 2. LoadingGate 打开的对手会话必须被拒绝
      Session loadingOpp = registerGameSession(ctx, "p12-opp-loading", chOppLoading, "P12OppLoad");
      loadingOpp.characterId(302);
      loadingOpp.gate().open("stage-transition");
      check(
          finder.invoke(null, ctx, requester, 302) == null,
          "findActiveOpponentSession rejects loading-gate-open opponent");

      // 3. LoadingGate 溢出异常终态的对手会话必须被拒绝
      Session overflowOpp = registerGameSession(ctx, "p12-opp-ovf", chOppOverflow, "P12OppOvf");
      overflowOpp.characterId(303);
      overflowLoadingGate(overflowOpp);
      check(
          finder.invoke(null, ctx, requester, 303) == null,
          "findActiveOpponentSession rejects overflowed-gate opponent");

      // 4. 正例对照：活跃归属且门控健康的对手会话正常命中
      Session healthyOpp = registerGameSession(ctx, "p12-opp-ok", chOppHealthy, "P12OppOk");
      healthyOpp.characterId(304);
      check(
          finder.invoke(null, ctx, requester, 304) == healthyOpp,
          "findActiveOpponentSession returns active owned non-loading opponent");
    } finally {
      chReq.finishAndReleaseAll();
      chOppNonOwner.finishAndReleaseAll();
      chOppLoading.finishAndReleaseAll();
      chOppOverflow.finishAndReleaseAll();
      chOppHealthy.finishAndReleaseAll();
    }
  }

  private static void verifyP12DispatchAndSyncPostCommitGuards(GameContext ctx) throws Exception {
    Method dispatchAndSync =
        P12WaveRouter.class.getDeclaredMethod(
            "dispatchAndSync",
            GameContext.class,
            SqliteWriteBatchEngine.class,
            Session.class,
            Packet.class,
            P12StockSyncSender.PostCommitSync.class);
    dispatchAndSync.setAccessible(true);

    var chRevoked = new EmbeddedChannel();
    var chEvicted = new EmbeddedChannel();
    var chWinner = new EmbeddedChannel();
    try {
      Packet raidQuery = new Packet(0xA177, new byte[0]);

      // 1. 已撤销会话在 dispatchAndSync 中不得发送 pendingReplies
      Session revoked = makeOwnedSession(ctx, "p12-sync-revoked", chRevoked, "P12SyncRev", 401);
      revoked.revoke();
      drainPackets(chRevoked);
      dispatchAndSync.invoke(
          null, ctx, null, revoked, raidQuery, new P12StockSyncSender.PostCommitSync());
      check(
          drainPackets(chRevoked).isEmpty(),
          "dispatchAndSync suppresses pendingReplies for revoked session");

      // 2. 被顶号的非活跃归属会话不得发送 pendingReplies
      Session evicted = makeOwnedSession(ctx, "p12-sync-evicted", chEvicted, "P12SyncOwn", 402);
      Session winner = makeOwnedSession(ctx, "p12-sync-winner", chWinner, "P12SyncOwn", 402);
      drainPackets(chEvicted);
      dispatchAndSync.invoke(
          null, ctx, null, evicted, raidQuery, new P12StockSyncSender.PostCommitSync());
      check(
          drainPackets(chEvicted).isEmpty(),
          "dispatchAndSync suppresses pendingReplies for non-owner session");

      // 3. 正例对照：活跃归属会话正常收到 pendingReplies
      drainPackets(chWinner);
      dispatchAndSync.invoke(
          null, ctx, null, winner, raidQuery, new P12StockSyncSender.PostCommitSync());
      check(
          !drainPackets(chWinner).isEmpty(),
          "dispatchAndSync delivers pendingReplies to active owned session");
    } finally {
      chRevoked.finishAndReleaseAll();
      chEvicted.finishAndReleaseAll();
      chWinner.finishAndReleaseAll();
    }
  }

  private static void verifyPhase8AwakeningExpiryBroadcastGuards(GameContext ctx) {
    var chRevoked = new EmbeddedChannel();
    var chEvicted = new EmbeddedChannel();
    var chWinner = new EmbeddedChannel();
    var chPeer = new EmbeddedChannel();
    try {
      Session peer = registerGameSession(ctx, "awk-peer", chPeer, "AwkPeerAcct");
      configureDungeonAwakeningSession(peer, 500, 5000, "Dungeon_AwkGuard", "run-awk-guard");

      // 1. 已撤销会话觉醒到期：清理 Map 状态，但 0 广播
      Session revoked = registerGameSession(ctx, "awk-revoked", chRevoked, "AwkRevAcct");
      configureDungeonAwakeningSession(revoked, 501, 5001, "Dungeon_AwkGuard", "run-awk-guard");
      long t0 = System.currentTimeMillis();
      activateAwakening(ctx, revoked, t0);
      drainPackets(chRevoked);
      drainPackets(chPeer);
      revoked.revoke();
      long tExp = t0 + Phase8GameplayRouter.AWAKENING_MODE_DURATION_MS;
      check(
          Phase8GameplayRouter.expireAwakeningModeIfNeeded(ctx, revoked, tExp),
          "expireAwakeningModeIfNeeded clears expired state for revoked session");
      check(
          !Phase8GameplayRouter.isAwakeningModeActive(501, tExp),
          "revoked session awakening state removed from map");
      check(
          drainPackets(chRevoked).isEmpty() && drainPackets(chPeer).isEmpty(),
          "revoked session awakening expiry emits 0 broadcasts");

      // 2. 被顶号的非活跃归属会话觉醒到期：清理 Map 状态，但 0 广播
      Session evicted = registerGameSession(ctx, "awk-evicted", chEvicted, "AwkOwnAcct");
      configureDungeonAwakeningSession(evicted, 502, 5002, "Dungeon_AwkGuard", "run-awk-guard");
      activateAwakening(ctx, evicted, t0);
      drainPackets(chEvicted);
      drainPackets(chPeer);
      Session winner = registerGameSession(ctx, "awk-winner", chWinner, "AwkOwnAcct");
      configureDungeonAwakeningSession(winner, 503, 5003, "Dungeon_AwkGuard", "run-awk-guard");
      check(
          Phase8GameplayRouter.expireAwakeningModeIfNeeded(ctx, evicted, tExp),
          "expireAwakeningModeIfNeeded clears expired state for evicted session");
      check(
          !Phase8GameplayRouter.isAwakeningModeActive(502, tExp),
          "evicted session awakening state removed from map");
      check(
          drainPackets(chEvicted).isEmpty() && drainPackets(chPeer).isEmpty(),
          "evicted session awakening expiry emits 0 broadcasts");

      // 3. 正例对照：活跃归属会话到期广播 0x4DF6 给自身与同副本队友
      activateAwakening(ctx, winner, t0);
      drainPackets(chWinner);
      drainPackets(chPeer);
      check(
          Phase8GameplayRouter.expireAwakeningModeIfNeeded(ctx, winner, tExp),
          "expireAwakeningModeIfNeeded converges active owned session");
      check(
          drainPackets(chWinner).stream().anyMatch(p -> p.opcode() == OP_DEADLY_SKILL_MODE)
              && drainPackets(chPeer).stream().anyMatch(p -> p.opcode() == OP_DEADLY_SKILL_MODE),
          "active owned session expiry broadcasts close frame to self and peer");
    } finally {
      Phase8GameplayRouter.clearAwakeningState(501);
      Phase8GameplayRouter.clearAwakeningState(502);
      Phase8GameplayRouter.clearAwakeningState(503);
      chRevoked.finishAndReleaseAll();
      chEvicted.finishAndReleaseAll();
      chWinner.finishAndReleaseAll();
      chPeer.finishAndReleaseAll();
    }
  }

  private static void verifyPhase9OfflineSettlementGuards(GameContext ctx, Database db)
      throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute("INSERT OR IGNORE INTO account(id,login) VALUES(9101,'P9SyncAcct')");
      stmt.execute(
          "INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
              + " VALUES(9101,9101,0,'P9SyncHero',10,60,5000)");
    }
    Method pushSync =
        Phase9GameplayRouter.class.getDeclaredMethod(
            "pushOfflineSettlementSync",
            GameContext.class,
            Session.class,
            long.class,
            Phase9Offline.OnlineSessionSettlement.class);
    pushSync.setAccessible(true);
    var settlement =
        new Phase9Offline.OnlineSessionSettlement(
            new Phase9Offline.SessionActiveSummary(
                new Phase9Offline.SettlementResult(600L, 600L, 100L, 1_700_000_600L, false),
                false,
                0,
                0,
                0),
            5100L,
            List.of());

    var ch = new EmbeddedChannel();
    var chOther = new EmbeddedChannel();
    try {
      Session active = makeOwnedSession(ctx, "p9-sync-ok", ch, "P9SyncAcct", 9101);
      // 1. 加载门控打开时跳过推送
      active.gate().open("p9-loading");
      drainPackets(ch);
      pushSync.invoke(null, ctx, active, 9101L, settlement);
      check(drainPackets(ch).isEmpty(), "pushOfflineSettlementSync skips loading-gate-open session");
      active.gate().discard("done");

      // 2. 加载门控溢出异常时跳过推送
      Session ovf = makeOwnedSession(ctx, "p9-sync-ovf", ch, "P9SyncAcct", 9101);
      overflowLoadingGate(ovf);
      drainPackets(ch);
      pushSync.invoke(null, ctx, ovf, 9101L, settlement);
      check(drainPackets(ch).isEmpty(), "pushOfflineSettlementSync skips overflowed-gate session");

      // 3. 正例对照：活跃健康会话收到金币同步帧
      Session healthy = makeOwnedSession(ctx, "p9-sync-healthy", ch, "P9SyncAcct", 9101);
      drainPackets(ch);
      pushSync.invoke(null, ctx, healthy, 9101L, settlement);
      check(!drainPackets(ch).isEmpty(), "pushOfflineSettlementSync sends gold sync to healthy owner");

      // 4. 被顶号（非活跃归属）时跳过推送
      makeOwnedSession(ctx, "p9-sync-winner", chOther, "P9SyncAcct", 9101);
      drainPackets(ch);
      pushSync.invoke(null, ctx, healthy, 9101L, settlement);
      check(drainPackets(ch).isEmpty(), "pushOfflineSettlementSync skips evicted non-owner session");

      // 5. 已撤销会话跳过推送
      Session revoked = makeOwnedSession(ctx, "p9-sync-rev", ch, "P9SyncAcct", 9101);
      revoked.revoke();
      drainPackets(ch);
      pushSync.invoke(null, ctx, revoked, 9101L, settlement);
      check(drainPackets(ch).isEmpty(), "pushOfflineSettlementSync skips revoked session");

      // 6. settleSessionIfNeeded 遇非预期故障向上抛出受控异常，禁止静默吞错
      verifyPhase9SettleFailurePropagates(ctx, ch);
    } finally {
      ch.finishAndReleaseAll();
      chOther.finishAndReleaseAll();
    }
  }

  private static void verifyPhase9SettleFailurePropagates(GameContext ctx, EmbeddedChannel ch)
      throws Exception {
    Method settle =
        Phase9GameplayRouter.class.getDeclaredMethod(
            "settleSessionIfNeeded", GameContext.class, Session.class, Phase9Endgame.class);
    settle.setAccessible(true);
    Session probe = makeOwnedSession(ctx, "p9-settle-err", ch, "P9SyncAcct", 9101);
    Clock failingClock =
        new Clock() {
          @Override
          public java.time.ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
          }

          @Override
          public Clock withZone(java.time.ZoneId zone) {
            return this;
          }

          @Override
          public java.time.Instant instant() {
            throw new IllegalStateException("injected-settlement-failure");
          }
        };
    Path tmpDir = Files.createTempDirectory("p9-settle-err-");
    Path soloPath = tmpDir.resolve("solo.db");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    boolean threw = false;
    try (Database soloDb = new Database(soloPath.toString(), SoloBalance.from(props))) {
      Phase9Endgame brokenGame =
          new Phase9Endgame(
              soloDb, 9101L, ctx.config().resourceRoot(), failingClock, null, null);
      try {
        settle.invoke(null, ctx, probe, brokenGame);
      } catch (InvocationTargetException ex) {
        threw = ex.getCause() instanceof IllegalStateException;
      }
    } finally {
      Files.deleteIfExists(soloPath);
      Files.deleteIfExists(Path.of(soloPath + "-wal"));
      Files.deleteIfExists(Path.of(soloPath + "-shm"));
      Files.deleteIfExists(tmpDir);
    }
    check(threw, "settleSessionIfNeeded propagates unexpected RuntimeException instead of swallowing");
  }

  private static void overflowLoadingGate(Session session) {
    session.gate().open("overflow-probe");
    session.gate().intercept(0xF704, new byte[(int) LoadingGate.MAX_BUFFERED_BYTES + 1]);
  }

  private static void configureDungeonAwakeningSession(
      Session session, int charId, int serial, String stage, String runId) {
    session.characterId(charId);
    session.playerSerial(serial);
    session.villageEntry(false);
    session.currentStage(stage);
    session.dungeonRunId(runId);
    session.stageRoom();
  }

  private static void activateAwakening(GameContext ctx, Session session, long nowMs) {
    Phase8GameplayRouter.setServerAwakeningGauge(
        session.characterId(), Phase8GameplayRouter.SERVER_MAX_AWAKENING_GAUGE);
    Packet activateReq =
        signedPacket(
            OP_DEADLY_SKILL_MODE,
            Phase8GameplayRouter.deadlySkillModeReply(
                    session.playerSerial(),
                    true,
                    Phase8GameplayRouter.SERVER_MAX_AWAKENING_GAUGE,
                    1L,
                    Phase8GameplayRouter.SERVER_MAX_AWAKENING_GAUGE,
                    Phase8GameplayRouter.SERVER_MAX_AWAKENING_GAUGE)
                .body());
    Phase8GameplayRouter.handleDeadlySkillMode(ctx, session, activateReq, nowMs);
  }

  private static void shareStageRoom(Session owner, Session peer) throws Exception {
    Field actorsField = Session.class.getDeclaredField("actors");
    actorsField.setAccessible(true);
    Object peerActors = actorsField.get(peer);
    Field roomField = peerActors.getClass().getDeclaredField("stageRoom");
    roomField.setAccessible(true);
    roomField.set(peerActors, owner.stageRoom());
  }

  private static Session makeOwnedSession(
      GameContext ctx, String id, EmbeddedChannel ch, String account, int charId) {
    Session s = new Session(id, ch, Stage.GAME);
    s.account(account);
    s.characterId(charId);
    ctx.sessions().claimAccountOwnership(s);
    return s;
  }

  private static Session registerGameSession(
      GameContext ctx, String id, EmbeddedChannel ch, String account) {
    Session s = makeOwnedSession(ctx, id, ch, account, 101);
    ctx.sessions().add(s);
    return s;
  }

  private static GameContext openGameContext(Path dir, Database db) throws Exception {
    String prevDb = System.getProperty("jfzr.db.path");
    System.setProperty("jfzr.db.path", dir.resolve("fixture.db").toString());
    try {
      ServerConfig config = ServerConfig.load();
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } finally {
      if (prevDb == null) {
        System.clearProperty("jfzr.db.path");
      } else {
        System.setProperty("jfzr.db.path", prevDb);
      }
    }
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            int len = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
            int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
            byte[] body = Arrays.copyOfRange(raw, pos + FrameCodec.HEADER_LEN, pos + len);
            out.add(new Packet(op, body));
            pos += len;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  @FunctionalInterface
  private interface RouterCall {
    boolean invoke(GameContext ctx, Session session, Packet packet);
  }
}
