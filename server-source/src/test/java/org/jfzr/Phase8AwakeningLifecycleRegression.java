// 【模块职责】验证 Phase8 觉醒模式存活校验、sendError 真实状态回包、boundRunId 跨局隔离与离场/死亡清理钩子。
// 【上游入口与下游输出】独立 main 测试入口，调用 Phase8GameplayRouter、TownServiceRouter、StageLifecycleRouter 与 StageProjectileContact。
// 【线程模型与不变量】所有测试在隔离临时目录 SQLite 库中运行，使用 EmbeddedChannel 验证回包与 15 秒事件循环定时器。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增觉醒状态机或离场/死亡清理逻辑时同步补充本回归并保持退出码 0。

package org.jfzr;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.feature.SpecialAttackStateService;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.ReviveCodec;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class Phase8AwakeningLifecycleRegression {
  private static final int OP_DEADLY_SKILL_MODE = 0x4DF6;
  private static int assertions;

  private record DeadlyReply(int serial, int activated, long fullGauge, long gaugeIndex, long point, long maxPoint) {}

  private Phase8AwakeningLifecycleRegression() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("jfzr-p8-awk-lifecycle-");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      ServerConfig cfg = buildTempConfig(tmpDir);
      try (Database db = new Database(tmpDir.resolve("awk-lifecycle.db").toString(), cfg.soloBalance())) {
        db.applySchema();
        try (GameContext ctx = newGameContext(cfg, db)) {
          Session session = createAuthorizedCombatSession(ctx, db, channel, 4091, 9101, "Dungeon_A", "run-A");
          verifyDeadPlayerActivationRejected(ctx, session, channel);
          verifyTruthfulErrorReplyWhileActive(ctx, session, channel);
          verifyBoundRunIdIsolationOnCharge(ctx, session, channel);
          verifySceneLeaveAndRunResetHooks(ctx, db, session, channel);
          verifyFatalProjectileContactClearsAwakening(ctx, session, channel);
        }
      }
      System.out.println("PASS Phase8AwakeningLifecycleRegression assertions=" + assertions);
    } finally {
      Phase8GameplayRouter.clearAwakeningState(4091);
      channel.finishAndReleaseAll();
      deleteRecursively(tmpDir);
    }
  }

  private static void verifyDeadPlayerActivationRejected(
      GameContext ctx, Session session, EmbeddedChannel channel) throws Exception {
    int charId = session.characterId();
    Phase8GameplayRouter.clearAwakeningState(charId);
    Phase8GameplayRouter.setServerAwakeningGauge(charId, 1000L);
    drainDeadlyReplies(channel);

    for (double badHp : new double[] {0.0, -5.0, Double.NaN}) {
      session.combatPlayerHp(badHp);
      boolean handled = invokePhase8Handle(ctx, session, buildDeadlyModePacket(9101, 1, 1000L, 1L, 1000L, 1000L));
      check(handled, "Phase8GameplayRouter.handle handled dead-player 0x4DF6 hp=" + badHp);
      List<DeadlyReply> replies = drainDeadlyReplies(channel);
      check(replies.size() == 1, "dead player received 1x 0x4DF6 error reply hp=" + badHp);
      check(replies.get(0).activated() == 0, "dead player error reply activated=0 hp=" + badHp);
      check(replies.get(0).point() == 1000L, "dead player error reply preserves 1000 gauge hp=" + badHp);
      check(
          !Phase8GameplayRouter.isAwakeningModeActive(charId, System.currentTimeMillis()),
          "dead player must not enter active awakening mode hp=" + badHp);
      check(
          Phase8GameplayRouter.serverAwakeningGauge(charId) == 1000L,
          "dead player awakening gauge must not be consumed hp=" + badHp);
    }
    session.combatPlayerHp(500.0);
  }

  private static void verifyTruthfulErrorReplyWhileActive(
      GameContext ctx, Session session, EmbeddedChannel channel) throws Exception {
    int charId = session.characterId();
    Phase8GameplayRouter.clearAwakeningState(charId);
    Phase8GameplayRouter.setServerAwakeningGauge(charId, 1000L);
    session.combatPlayerHp(500.0);
    drainDeadlyReplies(channel);

    boolean ok = invokePhase8Handle(ctx, session, buildDeadlyModePacket(9101, 1, 1000L, 2L, 1000L, 1000L));
    check(ok, "living player activated awakening mode");
    List<DeadlyReply> activateReplies = drainDeadlyReplies(channel);
    check(activateReplies.size() == 1 && activateReplies.get(0).activated() == 1, "activate reply activated=1");

    // 1) Duplicate activation while active
    invokePhase8Handle(ctx, session, buildDeadlyModePacket(9101, 1, 1000L, 2L, 0L, 1000L));
    List<DeadlyReply> dupReplies = drainDeadlyReplies(channel);
    long nowAfterDup = System.currentTimeMillis();
    check(dupReplies.size() == 1, "duplicate activation received 1x 0x4DF6 error reply");
    check(dupReplies.get(0).activated() == 1, "duplicate activation error reply keeps activated=1");
    check(dupReplies.get(0).gaugeIndex() == 2L, "duplicate activation error reply preserves gaugeIndex=2");
    check(dupReplies.get(0).point() > 0L, "duplicate activation error reply reports positive effectiveGaugePoint");
    check(Phase8GameplayRouter.isAwakeningModeActive(charId, nowAfterDup), "server remains active after duplicate");

    // 2) Forged reqPoint while active
    invokePhase8Handle(ctx, session, buildDeadlyModePacket(9101, 0, 1000L, 2L, 9999L, 1000L));
    List<DeadlyReply> forgedReplies = drainDeadlyReplies(channel);
    check(forgedReplies.size() == 1, "forged deactivate received 1x 0x4DF6 error reply");
    check(forgedReplies.get(0).activated() == 1, "forged deactivate error reply keeps activated=1");
    check(forgedReplies.get(0).point() > 0L, "forged deactivate error reply reports positive effectiveGaugePoint");
    check(
        Phase8GameplayRouter.isAwakeningModeActive(charId, System.currentTimeMillis()),
        "server remains active after forged deactivate");
  }

  private static void verifyBoundRunIdIsolationOnCharge(
      GameContext ctx, Session session, EmbeddedChannel channel) {
    int charId = session.characterId();
    Phase8GameplayRouter.clearAwakeningState(charId);
    Phase8GameplayRouter.setServerAwakeningGauge(charId, 1000L);
    session.villageEntry(false);
    session.currentStage("Dungeon_A");
    session.dungeonRunId("run-A");
    session.combatPlayerHp(500.0);
    session.stageRoom();
    drainDeadlyReplies(channel);

    long t0 = System.currentTimeMillis();
    Phase8GameplayRouter.handleDeadlySkillMode(
        ctx, session, buildDeadlyModePacket(9101, 1, 1000L, 1L, 1000L, 1000L), t0);
    drainDeadlyReplies(channel);
    check(Phase8GameplayRouter.isAwakeningModeActive(charId, t0 + 100L), "active in run-A");

    // Switch directly to run-B without calling onSceneLeave: session-aware charge must isolate & clear old timer
    session.dungeonRunId("run-B");
    long charged = Phase8GameplayRouter.chargeServerAwakeningGauge(session, 50L);
    check(charged == 50L, "chargeServerAwakeningGauge(session, 50L) accumulates to 50 in run-B");
    check(
        !Phase8GameplayRouter.isAwakeningModeActive(charId, t0 + 100L),
        "old run-A active state cleared on run-B charge");
    channel.advanceTimeBy(16_000L, TimeUnit.MILLISECONDS);
    channel.runScheduledPendingTasks();
    check(drainDeadlyReplies(channel).isEmpty(), "cancelled run-A timer emits no stale close broadcast");
  }

  private static void verifySceneLeaveAndRunResetHooks(
      GameContext ctx, Database db, Session session, EmbeddedChannel channel) throws Exception {
    int charId = session.characterId();
    P12WaveStateDao waveDao = new P12WaveStateDao(db);
    GameHandler game = new GameHandler(ctx);

    // 1) TownServiceRouter.resetDungeonStateOnReturnVillage clears memory awakening + DB special attack session
    activateForRun(ctx, session, channel, "run-town-return");
    long now = System.currentTimeMillis();
    SpecialAttackStateService.chargeGauge(waveDao, charId, 200, now);
    Method resetVillage = Class.forName("org.jfzr.handler.TownServiceRouter")
        .getDeclaredMethod("resetDungeonStateOnReturnVillage", GameHandler.class, Session.class);
    resetVillage.setAccessible(true);
    resetVillage.invoke(null, game, session);
    check(
        !Phase8GameplayRouter.isAwakeningModeActive(charId, now + 100L),
        "TownServiceRouter.resetDungeonStateOnReturnVillage cleared awakening mode");
    channel.advanceTimeBy(16_000L, TimeUnit.MILLISECONDS);
    channel.runScheduledPendingTasks();
    check(drainDeadlyReplies(channel).isEmpty(), "return-village cancelled 15s awakening timer");

    // 2) StageLifecycleRouter.resetRunCombatState clears awakening mode and lets next run charge
    activateForRun(ctx, session, channel, "run-before-reset");
    Method resetRun = Class.forName("org.jfzr.handler.StageLifecycleRouter")
        .getDeclaredMethod("resetRunCombatState", Session.class, boolean.class, String.class);
    resetRun.setAccessible(true);
    resetRun.invoke(null, session, false, "run-after-reset");
    check(
        !Phase8GameplayRouter.isAwakeningModeActive(charId, System.currentTimeMillis()),
        "StageLifecycleRouter.resetRunCombatState cleared awakening mode");
    check(
        Phase8GameplayRouter.chargeServerAwakeningGauge(session, 50L) == 50L,
        "post-resetRunCombatState run-after-reset accumulates +50 gauge");
  }

  private static void verifyFatalProjectileContactClearsAwakening(
      GameContext ctx, Session session, EmbeddedChannel channel) throws Exception {
    int charId = session.characterId();
    activateForRun(ctx, session, channel, "run-fatal-hit");
    session.actorStatusValues(java.util.Map.of("MaxHp", 100.0));
    session.combatPlayerHp(100.0);
    StageCombatState room = session.stageRoom().combat();

    AtomicInteger deadPackets = new AtomicInteger();
    java.util.function.BiConsumer<Integer, byte[]> capture =
        (op, body) -> {
          if (op == ReviveCodec.PLAYER_DEAD) {
            deadPackets.incrementAndGet();
          }
        };
    Method finishContact = Class.forName("org.jfzr.protocol.StageProjectileContact")
        .getDeclaredMethod(
            "finishProjectileContact",
            StageCombatState.class,
            Session.class,
            java.util.function.BiConsumer.class,
            int.class,
            int.class,
            boolean.class,
            boolean.class,
            int.class,
            org.jfzr.combat.SkillCast.Contact.class,
            boolean.class,
            boolean.class,
            boolean.class,
            boolean.class,
            long.class,
            double.class);
    finishContact.setAccessible(true);
    boolean applied = (boolean) finishContact.invoke(
        null, room, session, capture, session.playerSerial(), 77001, false, false, 77001,
        null, false, false, false, false, System.currentTimeMillis(), 150.0);
    check(applied, "fatal monster hit applied to player");
    check(deadPackets.get() == 1, "fatal monster hit emitted ReviveCodec.PLAYER_DEAD");
    check(session.combatPlayerHp() == 0.0, "fatal monster hit reduced player HP to 0.0");
    check(
        !Phase8GameplayRouter.isAwakeningModeActive(charId, System.currentTimeMillis()),
        "fatal player hit cleared active awakening mode");
    channel.advanceTimeBy(16_000L, TimeUnit.MILLISECONDS);
    channel.runScheduledPendingTasks();
    check(drainDeadlyReplies(channel).isEmpty(), "fatal player hit cancelled 15s awakening timer");
  }

  private static void activateForRun(
      GameContext ctx, Session session, EmbeddedChannel channel, String runId) {
    int charId = session.characterId();
    Phase8GameplayRouter.clearAwakeningState(charId);
    Phase8GameplayRouter.setServerAwakeningGauge(charId, 1000L);
    session.villageEntry(false);
    session.currentStage("Dungeon_A");
    session.dungeonRunId(runId);
    session.combatPlayerHp(500.0);
    session.stageRoom();
    drainDeadlyReplies(channel);
    Phase8GameplayRouter.handleDeadlySkillMode(
        ctx, session, buildDeadlyModePacket(9101, 1, 1000L, 1L, 1000L, 1000L), System.currentTimeMillis());
    drainDeadlyReplies(channel);
    check(Phase8GameplayRouter.isAwakeningModeActive(charId, System.currentTimeMillis()), "activated for " + runId);
  }

  private static Session createAuthorizedCombatSession(
      GameContext ctx, Database db, EmbeddedChannel channel,
      int charId, int playerSerial, String stageId, String runId) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.executeUpdate(
          "INSERT OR REPLACE INTO account(id, login, password_hash) VALUES(4091, 'awk_user', 'x')");
      st.executeUpdate(
          "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold) "
              + "VALUES(" + charId + ", 4091, 0, 'AwkHero', 1, 60, 0, 100)");
    }
    Session session = new Session("awk-lifecycle-" + charId, channel, Stage.GAME);
    session.account("awk_user");
    session.accountId(4091L);
    var role = ctx.characters().findById((long) charId);
    check(role != null, "seeded character exists");
    session.selectCharacter(role);
    session.playerSerial(playerSerial);
    session.villageEntry(false);
    session.currentStage(stageId);
    session.dungeonRunId(runId);
    session.combatPlayerHp(500.0);
    session.stageRoom();
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static boolean invokePhase8Handle(GameContext ctx, Session session, Packet packet) throws Exception {
    Method handle = Phase8GameplayRouter.class.getDeclaredMethod(
        "handle", GameContext.class, Session.class, Packet.class);
    handle.setAccessible(true);
    return (boolean) handle.invoke(null, ctx, session, packet);
  }

  private static Packet buildDeadlyModePacket(
      int serial, int activated, long fullGauge, long gaugeIndex, long point, long maxPoint) {
    byte[] payload =
        new PacketWriter()
            .u32(serial)
            .u8(activated)
            .fieldTag("GaugeData")
            .fieldTag("Apple::GaugeData")
            .u32(fullGauge)
            .u32(gaugeIndex)
            .u32(point)
            .u32(maxPoint)
            .toByteArray();
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    int[] header = {
      total & 0xFF, (total >>> 8) & 0xFF, stream & 0xFF, (stream >>> 8) & 0xFF,
      OP_DEADLY_SKILL_MODE & 0xFF, (OP_DEADLY_SKILL_MODE >>> 8) & 0xFF
    };
    for (int b : header) {
      crc = crcStep(crc, b);
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i] & 0xFF);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(OP_DEADLY_SKILL_MODE, body);
  }

  private static int crcStep(int crc, int b) {
    int v = ((crc >>> 8) ^ b) << 8;
    for (int bit = 0; bit < 8; bit++) {
      v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((crc << 8) & 0xFFFF) ^ v;
  }

  private static List<DeadlyReply> drainDeadlyReplies(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<DeadlyReply> replies = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      try {
        byte[] bytes = new byte[buf.readableBytes()];
        buf.readBytes(bytes);
        for (int off = 0; off + 6 <= bytes.length; ) {
          int len = (bytes[off] & 255) | ((bytes[off + 1] & 255) << 8);
          if (len < 6 || len > bytes.length - off) {
            break;
          }
          int op = (bytes[off + 4] & 255) | ((bytes[off + 5] & 255) << 8);
          if (op == OP_DEADLY_SKILL_MODE) {
            byte[] body = Arrays.copyOfRange(bytes, off + 6, off + len);
            replies.add(parseDeadlyReply(new Packet(op, body)));
          }
          off += len;
        }
      } finally {
        buf.release();
      }
    }
    return replies;
  }

  private static DeadlyReply parseDeadlyReply(Packet packet) {
    PacketReader reader = new PacketReader(packet.body());
    int serial = (int) reader.u32();
    int activated = reader.u8();
    reader.u16(); // GaugeData tag
    reader.u16(); // Apple::GaugeData tag
    long fullGauge = reader.u32();
    long gaugeIndex = reader.u32();
    long point = reader.u32();
    long maxPoint = reader.u32();
    return new DeadlyReply(serial, activated, fullGauge, gaugeIndex, point, maxPoint);
  }

  private static ServerConfig buildTempConfig(Path tmpDir) {
    ServerConfig base = ServerConfig.load();
    Path resDir = Files.isDirectory(Path.of("resource-minimal"))
        ? Path.of("resource-minimal")
        : Path.of("../resource-minimal");
    return new ServerConfig(
        base.bindAddress(), base.worldStatusPort(), base.gatewayPort(), base.gamePort(),
        tmpDir.resolve("awk-lifecycle.db").toString(), resDir.toAbsolutePath().toString(),
        base.frameMode(), base.frameDumpLimit(), base.worldName(), base.worldStatusText(),
        base.advertiseHost(), base.logLevel(), base.worldStatusReplyEnabled(),
        base.worldStatusReplyOp(), base.handshakeReplyEnabled(), base.loginBatchReplayEnabled(),
        base.loginBatchReplyIndices(), base.autoAdvanceEnabled(), base.autoAdvanceSec(),
        base.roleListFrom(), base.roleListTo(), base.keepAliveSec(), base.keepAliveEnabled(),
        base.worldStatusPushHex(), base.soloBalance());
  }

  private static GameContext newGameContext(ServerConfig cfg, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(cfg, db);
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Phase8AwakeningLifecycleRegression failed: " + label);
    }
  }

  private static void deleteRecursively(Path dir) {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    } catch (Exception ignored) {
      // best-effort temp cleanup
    }
  }
}
