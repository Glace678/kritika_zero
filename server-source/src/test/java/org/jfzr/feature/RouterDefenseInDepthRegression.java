// 【模块职责】表驱动验证四支线路由器纵深会话守卫、P12 二十项直连重叠封杀及 Phase8 广播隔离。
// 【上游入口与下游输出】独立临时库与 EmbeddedChannel 驱动 P4/Phase8/Phase9/P12 路由器入口，校验拒绝与隔离。
// 【线程模型与不变量】单 JVM 无网络，所有测试会话隔离在临时 GameContext 中；不触碰真实存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更支线路由器守卫或广播边界时同步运行本回归与 ZenithDispatchRegression。

package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class RouterDefenseInDepthRegression {
  private static final int[] DIRECT_OWNED_OVERLAP = {
    0x082F, 0x22E3, 0x327F, 0x4063, 0x4247, 0x4350, 0x6ED8, 0x6FCB,
    0x77D2, 0x8192, 0x8674, 0x8712, 0xA12B, 0xC01A, 0xC3A1, 0xEA01,
    0xF0B6, 0x67B6, 0xA84E, 0xFE79
  };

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
